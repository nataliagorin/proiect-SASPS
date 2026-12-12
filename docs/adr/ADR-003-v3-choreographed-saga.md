# ADR-003: V3: Saga coreografiată cu event bus în memorie

- **Status:** propus
- **Data:** 2026-12-07
- **Variantă:** V3, pachetul `choreography`, bean `V3`

## Context

V1 (`plain`) face transferul procedural: un singur serviciu cheamă pe rând debitul, antifrauda, creditul, finalizarea și auditul, apoi decide compensarea. V2 mută aceeași logică într-un orchestrator explicit. V3 răspunde la întrebarea inversă: ce se întâmplă când nu există niciun coordonator? Fiecare participant reacționează la un eveniment și publică următorul (pattern-ul Observer).

Comparăm cu V1 și V2 pe aceleași criterii din [experiments.md](../experiments.md): corectitudinea (I1–I6), latența, fereastra de inconsistență, recuperarea și structura codului (H1–H3, H7 parțial, H8). Ca să fie comparabil, V3 folosește același strat comun (`Banks`, `FaultInjector`, antifraudă și audit simulate) și aceleași decizii de recuperare ca V1.

## Decizie

### Event bus în memorie, un fir fix per transfer

`TransferEventBus` are N executori cu câte un singur fir (`app.choreography.event-bus.threads`, implicit 16, nume `v3-event-bus-<i>`). Fiecare transfer merge pe firul ales după hash-ul cheii de idempotență, amestecat cu finalizatorul murmur3 înainte de modulo (vezi „Throughput sub concurență”).

- Evenimentele unui transfer se procesează pe rând și în ordinea publicării, fără lock-uri: ordinea e garantată de firul unic.
- Un eveniment republicat de replay merge pe același fir ca fluxul normal, deci cele două nu se suprapun pe aceeași cheie.
- O excepție într-un handler doar se loghează. Transferul rămâne `PENDING` și îl preia recuperarea.
- **Compromis:** firul e ocupat pe toată durata handler-elor unui transfer (debit, credit, finalizare, ~14 ms de I/O). Un alt transfer care ajunge pe același fir așteaptă în coadă, iar un handler lent (antifrauda cu latență, backoff-ul compensării) le blochează pe toate de pe firul lui.

### Evenimentele

Lista finală (13), toate record-uri dintr-o interfață `sealed` `TransferEvent`, fiecare cu tot `TransferRequest`:

`TransferRequested`, `Debited`, `DebitFailed`, `FraudApproved`, `FraudRejected`, `Credited`, `CreditFailed`, `Completed`, `Audited`, `Compensated`, `AlreadyProcessed`, `RecoveryNeeded`, `ReplayCompensationRequested`.

Față de planul inițial (8 evenimente) s-au adăugat:

| Eveniment | De ce |
|---|---|
| `DebitFailed` | Un debit eșuat (fonduri insuficiente sau bancă indisponibilă) nu avea eveniment final. Fără el, apelantul aștepta timeout-ul și primea greșit `awaitingRecovery`. |
| `Audited` | Rezultatul se dă după audit, ca latența să includă auditul, la fel ca în V1. |
| `RecoveryNeeded` | Compensarea sau `markCompleted` epuizate, ori starea destinației nesigură. Apelantul primește imediat `awaitingRecovery`, ca în V1, nu după timeout. |
| `AlreadyProcessed` | O cerere duplicat după ce prima s-a terminat. Rezultatul se ia din rândul existent, fără audit dublu și fără o citire în plus pe calea normală. |
| `ReplayCompensationRequested` | Refund-ul cerut de replay. Are altă politică decât compensarea normală (o singură încercare, fără erori injectate), deci are nevoie de alt eveniment. |

### Rezultat sincron peste un flux asincron

`ChoreographedTransferService` păstrează un `CompletableFuture` per cheie. Primul apel publică `TransferRequested`, iar apelurile concurente cu aceeași cheie așteaptă același future. Future-ul se completează pe `Audited`, `Compensated`, `DebitFailed`, `AlreadyProcessed` sau `RecoveryNeeded`.

Timeout-ul `app.choreography.result-timeout-ms` (2500 ms) e doar o plasă de siguranță pentru un eveniment care nu mai vine. La expirare, rezultatul se citește din rândul băncii sursă.

### Participanți Source/Target, nu Alpha/Beta

Transferurile merg în ambele direcții, deci participanții sunt numiți după rol: `SourceBankParticipant` (debit, finalizare, compensare) și `TargetBankParticipant` (credit). Lângă ei sunt `FraudParticipant` și `AuditParticipant`.

### Locurile `FaultInjector`

Aliniate cu celelalte variante (D6):

| `FaultPoint` | Unde | Efect |
|---|---|---|
| `AFTER_DEBIT` | `FraudParticipant`, la primirea `Debited` | `FraudRejected` → compensare → `COMPENSATED` |
| `FRAUD_TIMEOUT` | `SimulatedFraudCheckService` | `FraudRejected` → compensare → `COMPENSATED` |
| `AFTER_CREDIT` | `SourceBankParticipant`, la primirea `Credited` | se loghează; transferul se finalizează (`COMPLETED`) |
| `DURING_COMPENSATION` | compensarea normală, la fiecare încercare | retry cu backoff; epuizat → `RecoveryNeeded` |
| `AUDIT_FAILURE` | `SimulatedAuditService`, din `AuditParticipant` | 3 încercări; transferul rămâne `COMPLETED` |

`AFTER_DEBIT` stă la cel care primește `Debited`, nu la cel care îl publică. Altfel compensarea ar putea trece pe fir înaintea creditului aceluiași transfer și s-ar crea bani.

### Recuperarea: `ChoreographyReplay`

- Citește rândurile `PENDING` mai vechi de `app.choreography.replay.stale-after-ms` (5000 ms, ca V1) din ambele bănci.
- Sare cheile care încă au un future în așteptare.
- Dacă destinația are creditul, publică `Credited` (finalizare și audit). Altfel publică `ReplayCompensationRequested`.
- Refund-ul din replay are o singură încercare, fără erori injectate, fără backoff și fără `attemptCount`, identic cu `RecoveryJob`. Dacă pică, rândul rămâne pentru rularea următoare.
- La pornire, pragul trebuie să fie cel puțin 2 × timeout-ul rezultatului, ca evenimentele rămase în coadă după un timeout să fie procesate înainte de replay.

Replay-ul pornește doar cu `app.choreography.replay.enabled` (implicit `false`, ca să nu concureze cu `RecoveryJob` din V1).

## Alternative considerate

- **Broker extern (Kafka, RabbitMQ).** Durabil, dar aduce infrastructură și latență de rețea în plus, deci comparația cu V1 și V2 n-ar mai fi pe aceeași bază.
- **`ApplicationEventPublisher` din Spring.** Nu garantează ordinea per transfer și nu dă control asupra firelor.
- **Costul bus-ului în memorie:** evenimentele se pierd la crash. De aceea există `ChoreographyReplay`.

## Consecințe

### Diferențe față de V1

- **Cursa recuperare ↔ flux normal.** Dacă un transfer stă `PENDING` peste prag după ce a ieșit din map (după timeout), dar evenimentele lui sunt încă în coadă, refund-ul din replay poate trece înaintea creditului. Protecția e doar pragul, la fel ca în V1. 2PC nu are această cursă.
- **Finalizarea din replay** face audit și până la 3 încercări de `markCompleted`. `RecoveryJob` din V1 face o încercare și niciun audit.
- **Audit dublu posibil, rar.** Două rulări de replay pot republica același rând înainte să fie procesat primul `Credited`. Banii se mută o singură dată (`ChoreographyReplayIntegrationTest`).
- **Constanta `FRAUD_REJECTED`** are aceeași valoare ca în V1, în `FraudRejected.REJECTED_BY_FRAUD_CHECK`, pentru că V3 nu depinde de pachetul altei variante. Locul ei firesc ar fi `common`.

### Throughput sub concurență

Prima variantă alegea firul cu `floorMod(cheie.hashCode(), 16)`. `String.hashCode` e liniar în caractere și 31 ≡ −1 (mod 16), deci la cheile benchmark-ului (`<run>-<fir>-<i>`) firul ales e doar o sumă alternată de cifre. Doi apelanți aflați la o distanță fixă de transferuri cad pe același fir de fiecare dată, iar unul stă în coada celuilalt pe tot restul rulării. Cu 2 apelanți, 37% din transferuri porneau pe un fir ocupat (la întâmplare: 1 din 16, ~6%), iar timpul în plus era aproape numai așteptare în coadă: ~10 ms per transfer, cu handler-ele la fel de rapide ca la 1 fir. Amestecul murmur3 face alegerea uniformă și necorelată, iar ordinea per transfer rămâne aceeași (aceeași cheie, același fir).

Benchmark `--quick`, baseline, 0% erori, V1 și V3 în aceeași rulare (latență medie, tps):

| Fire | V1 | V3 înainte | V3 după |
|---|---|---|---|
| 1 | 14,5 ms, 69 tps | 15,4 ms, 65 tps | 14,3 ms, 70 tps |
| 2 | 13,8 ms, 144 tps | 24,2 ms, 82 tps | 14,7 ms, 136 tps |
| 16 | 24,2 ms, 642 tps | 61,8 ms, 202 tps | 45,8 ms, 335 tps |

Diferența rămasă de la 4 fire în sus vine din compromisul de mai sus. Cu 16 apelanți pe 16 fire alese la întâmplare, ~45% din transferuri găsesc firul ocupat, iar cu erori compensarea cu backoff ține firul și mai mult. V1 nu are coadă: fiecare apelant își face transferul pe firul lui. Pentru M3 propunem un executor serial per cheie peste un pool comun în locul lane-urilor fixe: ar elimina blocarea între transferuri și ar păstra ordinea per cheie.

### Reproductibilitate (regula 6)

V3 e reproductibil per transfer doar cu un singur apelant. În V1, erorile se trag pe firul apelantului (`benchmark-i`), care își face transferurile unul după altul. Așa, a k-a extragere cade mereu pe același transfer și pe același punct.

În V3, erorile se trag pe firele bus-ului. Un astfel de fir servește transferurile tuturor apelanților, într-o ordine care depinde de timing. Șirul de numere aleatoare al firului e același, dar sub concurență erorile cad pe alte transferuri la fiecare rulare.

Măsurătoare: seed 42, erori de 10% pe toate punctele, două rulări pe baze curate.

| | Rezultate diferite per transfer | Totaluri, rularea A / rularea B |
|---|---|---|
| V1, 16 fire × 250 | 0 din 4000 | identice |
| **V3, 16 fire × 250** | **1240 din 4000** | COMPENSATED 806 / 781, COMPLETED 3193 / 3217 |
| V1, 1 fir × 1000 | 0 | identice |
| V3, 1 fir × 1000 | 0 | identice |

`V3ReproducibilityTest` verifică forma serială (1 fir × 1000). Sub concurență, V3 e reproductibil doar statistic.

**Propunere pentru echipă:** erori deterministe per transfer. Seed-ul fiecărei extrageri s-ar deriva din seed, cheia de idempotență, `FaultPoint` și numărul încercării, nu din numele firului. Toate variantele ar deveni reproductibile per transfer și sub concurență, indiferent pe ce fir rulează pașii. Schimbarea atinge `SimulatedFaultInjector` și felul în care se trag erorile pentru toate variantele, deci se decide în echipă.

### Ce urmează

- Suita de teste de contract comună tuturor variantelor (I1–I6).
- Benchmark-ul trebuie să pornească `app.choreography.replay.enabled` pentru V3 și să oprească flag-ul de recuperare al lui V1 ([contracts.md](../contracts.md)). `QuiescenceAwaiter` și timeout-ul de quiescence pentru V3 trebuie să țină cont de replay (D8).
- Factory în `common` pentru „awaiting recovery fără id” (propunere pentru echipă). Azi V3 construiește direct `TransferResult` în `pendingWithoutId`, pentru un timeout în care rândul nu există încă.
