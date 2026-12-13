# Contracte comune

Tipurile din `ro.saga.transfer.common` sunt folosite de toate variantele de transfer, de benchmark și de partea web. Sunt înghețate la merge-ul PR-ului `feature/contracts`; orice schimbare ulterioară se discută în echipă, pentru că strică munca celorlalți.

## Tipuri

| Tip | Rol |
|---|---|
| `TransferService` | `TransferResult transfer(TransferRequest)`. Singura interfață pe care o folosește benchmark-ul. |
| `TransferRequest` | `idempotencyKey`, banca și contul sursă, banca și contul destinație, `amount`. Validează la construire: cheie nenulă, bănci diferite, sumă pozitivă cu cel mult 2 zecimale. |
| `TransferResult` | `transferId`, `outcome`, `status`, `message` (în engleză). `isSuccess()` este adevărat doar pentru `COMPLETED`. |
| `TransferOutcome` | `COMPLETED`, `REJECTED_INSUFFICIENT_FUNDS`, `REJECTED_FRAUD`, `FAILED_TECHNICAL`, `COMPENSATED`. |
| `TransferStatus` | `PENDING`, `COMPLETED`, `FAILED`, `COMPENSATED`. Se salvează ca text în coloana `transfer.status`. |
| `Bank` | `ALPHA`, `BETA` (`displayName()`: Alpha Bank, Beta Bank). |
| `FaultPoint`, `FaultInjector` | Locurile unde se injectează erori și sursa lor comună, cu probabilitate și seed. `FaultInjector.NONE` nu pică niciodată. |
| `BankUnavailableException` | Aruncată de injector și de serviciile simulate. Toate variantele o tratează ca eșec tehnic. |
| `FraudCheckService`, `FraudDecision` | Verificare antifraudă simulată: `APPROVED` sau `REJECTED`; poate arunca `BankUnavailableException` la timeout. |
| `AuditService` | Audit/notificare la finalul transferului. Dacă pică, se reia; nu anulează transferul. |

Implementările simulate sunt `SimulatedFaultInjector`, `SimulatedFraudCheckService` și `SimulatedAuditService` (pachetele `fault`, `fraud`, `audit`). Cu valorile implicite din `application.yml` nu pică nimic și antifrauda aprobă tot. Benchmark-ul le schimbă configurația între rulări cu `reconfigure(...)`. În testele unei variante, `FaultInjector` se poate da direct ca lambda.

## Fluxul și locurile de eșec

| Pas | Ce face | Tip | `FaultPoint` |
|---|---|---|---|
| 1 | Validare, verificare `idempotencyKey` | fără efect | – |
| 2 | Debit în banca sursă, transfer `PENDING` | compensabil | `AFTER_DEBIT` |
| 3 | Verificare antifraudă | fără efect | `FRAUD_TIMEOUT` |
| 4 | Credit în banca destinație (idempotent) | pivot | `AFTER_CREDIT` |
| 5 | `COMPLETED` + audit/notificare | reluabil | `AUDIT_FAILURE` |
| – | Refund (compensare) | – | `DURING_COMPENSATION` |

## Rezultat și stare

| Situație | `outcome` | `status` la întoarcerea apelului | Factory în `TransferResult` |
|---|---|---|---|
| Totul a mers | `COMPLETED` | `COMPLETED` | `completed(id)` |
| Fonduri insuficiente, nimic nu s-a schimbat | `REJECTED_INSUFFICIENT_FUNDS` | `FAILED` | `rejectedInsufficientFunds()` |
| Antifraudă a respins, debitul a fost returnat | `REJECTED_FRAUD` | `COMPENSATED` | `rejectedFraud(id)` |
| Antifraudă a respins înainte de commit, 2PC | `REJECTED_FRAUD` | `FAILED` | `rejectedFraudBeforeCommit()` |
| Eroare tehnică, debitul a fost returnat | `COMPENSATED` | `COMPENSATED` | `compensated(id, reason)` |
| Eroare tehnică înainte de orice efect | `FAILED_TECHNICAL` | `FAILED` | `failedBeforeDebit(reason)` |
| Eroare tehnică, compensarea nu a reușit încă | `FAILED_TECHNICAL` | `PENDING` (îl preia recuperarea) | `awaitingRecovery(id, reason)` |

Toate variantele construiesc rezultatul doar prin aceste metode, ca mesajele să fie la fel.

## Reguli de acceptare pentru orice variantă

1. După oprirea sarcinii, suma totală din cele două bănci este egală cu cea inițială (200.000 lei).
2. Niciun sold negativ.
3. După ce sistemul se liniștește, niciun transfer nu rămâne `PENDING`.
4. Aceeași `idempotencyKey` trimisă de două ori are efectul unei singure cereri: a doua cerere primește același rezultat ca prima, cu același id.
5. După repornirea aplicației în mijlocul sarcinii, recuperarea aduce sistemul în starea 1–3. La 2PC, crash-ul lasă tranzacții pregătite orfane; recuperarea face commit dacă decizia de commit e scrisă, altfel rollback.
6. Cu același seed, rezultatele sunt reproductibile. Azi se cere per transfer, la un singur apelant: seed-ul e per fir (propunerea de seed per transfer e în discuție).

## Fereastra de inconsistență

Timpul dintre `created_at` (commit-ul debitului) și `finalized_at` (starea terminală) al unui transfer, plus suma maximă aflată simultan în zbor. Se calculează din baza de date după rulare, la fel pentru toate variantele.

## Reguli comune pentru variantele M2

Fiecare variantă e scrisă de altă persoană. Regulile de mai jos țin variantele comparabile; orice abatere se discută în echipă înainte de cod. Planul complet e în [plan-m2.md](plan-m2.md).

### Ce scrie fiecare variantă și ce folosește în comun

| Variantă | Bean | Pachet | Autor |
|---|---|---|---|
| V1 Plain-Correct | `"V1"` | `plain` | Gorin Natalia |
| V2 Saga orchestrată (Command + State) | `"V2"` | `orchestration` | Gorin Natalia |
| V3 Saga coreografiată (Observer) | `"V3"` | `choreography` | Boboc Cristina |
| V4 Two-Phase Commit | `"V4"` | `twophase` | Ștefan Alexia |

1. Fiecare variantă scrie **de la zero doar logica fluxului**: pașii, ordinea, compensarea, retry-ul, recuperarea. Nu se copiază cod din V1 sau din altă variantă.
2. Fiecare variantă **folosește în comun**: contractele din `common`, operațiile pe bani din `bank` (`Banks`, `BankOperations`), `LedgerService`, serviciile simulate (`fault`, `fraud`, `audit`). Nicio variantă nu scrie SQL pe `account` sau `transfer` în pachetul ei.
3. Nicio variantă nu modifică pachetul altei variante. Schimbările în `common` și `bank` se anunță echipei, pentru că de ele depind toate variantele și benchmark-ul.
4. V4 are nevoie de debit și credit într-o tranzacție deschisă până la `PREPARE TRANSACTION`. Operațiile pentru asta se adaugă în `bank`, lângă cele existente, nu se duplică în `twophase`.

### Recuperarea

Fiecare variantă are propriul mecanism de recuperare, scris cu pattern-urile ei, și **propriul flag `enabled`**. Toate variantele rulează în aceeași aplicație, așa că **doar un mecanism de recuperare e pornit la un moment dat**; altfel două job-uri ar finaliza aceleași rânduri.

| Variantă | Flag | Implicit |
|---|---|---|
| V1 | `app.recovery.enabled` | `true` |
| V2 | `app.orchestration.recovery.enabled` | `false` |
| V3 | `app.choreography.replay.enabled` | `false` |
| V4 | `app.twophase.recovery.enabled` | `false` |

Benchmark-ul și testele pornesc flag-ul variantei măsurate și îl opresc pe al lui V1.

### Baza de date

- Migrațiile noi sunt **doar aditive**: coloane noi nullable sau tabele noi. Coloanele și constrângerile existente nu se schimbă.
- Convențiile din [data-model.md](data-model.md) rămân valabile pentru toate variantele: rândul din sursă e singurul care poate fi `PENDING` și singurul care primește `finalized_at`; rândul din destinație are aceeași cheie. Pe ele se bazează `LedgerService` și `GET /transfers/{cheie}`.

### Punctele de eroare

Fiecare variantă cheamă `FaultInjector` în aceleași locuri logice, ca o rată de eroare să însemne același lucru pentru toate. `FRAUD_TIMEOUT` și `AUDIT_FAILURE` sunt deja injectate în serviciile simulate; variantele cheamă singure doar celelalte trei.

| `FaultPoint` | V1 | V2 | V3 | V4 |
|---|---|---|---|---|
| `AFTER_DEBIT` | după debit | după pasul de debit | după evenimentul `Debited` | după `PREPARE` în sursă |
| `FRAUD_TIMEOUT` | în antifraudă | idem | idem | idem, înainte de `PREPARE` |
| `AFTER_CREDIT` | după credit | după pasul de credit | după evenimentul `Credited` | după `PREPARE` în destinație |
| `DURING_COMPENSATION` | la refund | în compensarea pasului de debit | în handler-ul de compensare | la `ROLLBACK PREPARED` |
| `AUDIT_FAILURE` | în audit | idem | idem | idem |

Rezultatul așteptat când punctul pică la fiecare încercare, verificat de suita de contract:

| `FaultPoint` | Saga (V1–V3) | 2PC (V4) |
|---|---|---|
| `AFTER_DEBIT` | `compensated(id, reason)`, debitul returnat | `failedBeforeDebit(reason)`, banii neatinși |
| `FRAUD_TIMEOUT` | `compensated(id, reason)`, debitul returnat | `failedBeforeDebit(reason)`, banii neatinși |
| `AFTER_CREDIT` | `completed(id)`, transferul merge înainte | `failedBeforeDebit(reason)`, banii neatinși |
| `DURING_COMPENSATION` (cu `AFTER_DEBIT`) | `awaitingRecovery(id, reason)`, recuperarea returnează debitul | `awaitingRecovery(id, reason)`, recuperarea face rollback |
| `AUDIT_FAILURE` | `completed(id)` | `completed(id)` |

La saga, punctul fără întoarcere e creditul. La 2PC e decizia de commit, scrisă după credit: o eroare înainte de ea nu lasă nimic scris și nicio tranzacție pregătită.

### Two-Phase Commit

V4 nu lasă rânduri `PENDING`: rândurile se scriu direct `COMPLETED`, la `COMMIT PREPARED`. În locul ferestrei de inconsistență, V4 raportează **timpul de blocare** al fiecărui transfer, de la primul `PREPARE TRANSACTION` până la ultimul `COMMIT PREPARED` (coloanele `lock_hold_*` din CSV).

### Intrarea în benchmark

Nicio variantă nu intră în campania de măsurători fără suita de contract comună (`AbstractTransferServiceContractTest`) verde. Fiecare autor adaugă subclasa pentru varianta lui.

## Proprietăți de configurare (nume convenite, fiecare PR le adaugă pe ale lui)

| Proprietate | Cine o adaugă | Sens |
|---|---|---|
| `app.fault.seed`, `app.fault.rate`, `app.fault.points` | `feature/fault-injection` | Seed, probabilitate (0–1) și punctele active |
| `app.fraud.latency-ms`, `app.fraud.max-amount`, `app.fraud.blocked-accounts` | `feature/fault-injection` | Latența simulată și regula determinist de respingere |
| `app.datasource.alpha-bank.hikari.maximum-pool-size`, `app.datasource.beta-bank.hikari.maximum-pool-size` | `feature/benchmark-profile` | Dimensiunea pool-ului per bancă |
| `app.compensation.max-attempts`, `app.compensation.backoff-ms` | varianta V1 | Retry la compensare |
| `app.recovery.enabled`, `app.recovery.interval-ms`, `app.recovery.stale-after-ms` | varianta V1 | Pornirea, frecvența și pragul jobului de recuperare |
| `app.orchestration.recovery.enabled` | varianta V2 | Pornirea recuperării V2 (implicit oprită) |
| `app.choreography.replay.enabled`, `.replay.interval-ms`, `.replay.stale-after-ms` | varianta V3 | Pornirea (implicit oprită), frecvența și pragul reluării V3 |
| `app.choreography.event-bus.threads`, `.event-bus.shutdown-timeout-ms`, `app.choreography.result-timeout-ms` | varianta V3 | Firele bus-ului de evenimente (implicit 16), cât așteaptă bus-ul la oprire (implicit 5000) și plasa de siguranță pentru rezultat (implicit 2500) |
| `app.twophase.recovery.enabled` | varianta V4 | Pornirea recuperării tranzacțiilor pregătite (implicit oprită) |
| `app.web.variant` | `feature/v1-plain-service` | Varianta folosită de `POST /transfers` (implicit `V1`) |
| `app.benchmark.variants`, `.transfers`, `.warmup-transfers`, `.failure-rates`, `.threads`, `.repetitions`, `.seed`, `.output-dir` | `feature/benchmark` | Matricea de rulare, în `application-benchmark.yml` |
| `app.benchmark.scenario` | `feature/benchmark` | Eticheta scenariului în CSV (`baseline`, `fraud`, `pool`, `contention`, `sampling`) |
| `app.benchmark.distribution`, `.hot-accounts`, `.zipf-exponent` | `feature/benchmark` | Alegerea conturilor: `uniform` pe 1–100 sau `zipf` pe conturile fierbinți 1..`hot-accounts` (contenție) |
| `app.benchmark.min-amount`, `.max-amount` | `feature/benchmark` | Sumele transferurilor, în lei întregi (implicit 1–50) |
| `app.benchmark.sample-interval-ms` | `feature/benchmark` | Intervalul de eșantionare a banilor în zbor (implicit 100) |
| `app.benchmark.git-sha`, `.docker-version` | `feature/benchmark` | Date de mediu primite de la `scripts/run-m1.sh`, scrise în CSV și `environment.json` |
| `app.benchmark.quiescence-timeout-ms` | benchmark-ul M2 | Cât așteaptă benchmark-ul să nu mai rămână nimic `PENDING`; implicit `2 × stale-after-ms + interval-ms` din setările variantei măsurate (`RecoverySettings`); o valoare explicită are prioritate |
| `app.benchmark.mode` | benchmark-ul M2 | `measure` (implicit) sau `recovery-only`: a doua jumătate a scenariului `crash`, fără reset, măsoară recuperarea variantei |
| `app.benchmark.chaos.latency-proxy`, `.latency-ms` | benchmark-ul M2 | Întârziere Toxiproxy pe toate răspunsurile unei bănci (`beta_bank`), pe toată rularea; doar cu profilul `chaos` |
| `app.benchmark.chaos.outage-proxy`, `.outage-start-ms`, `.outage-duration-ms` | benchmark-ul M2 | Banca tăiată la `start` după pornirea sarcinii, pentru `duration`; doar cu profilul `chaos` |
| `app.benchmark.chaos.toxiproxy-url` | benchmark-ul M2 | API-ul Toxiproxy (implicit `http://localhost:8474`) |

## Schema CSV a benchmark-ului

Cum se obține fiecare coloană și protocolul de rulare sunt în [experiments.md](experiments.md).

Un rând pe configurație și repetare, în `results/runs.csv`. Timpii sunt în milisecunde. Numerele folosesc punct zecimal indiferent de locale; o valoare care nu există (de exemplu nicio fereastră de inconsistență) e o celulă goală.

```
run_id, git_sha, timestamp, variant, scenario, repetition, seed, failure_rate, threads, pool_size,
transfers, completed, rejected_insufficient, rejected_fraud, failed_technical, compensated, pending_left,
money_before, money_after, money_lost,
inflight_mean_ms, inflight_p95_ms, inflight_max_money,
latency_mean_ms, latency_p50_ms, latency_p95_ms, latency_p99_ms,
duration_s, throughput_tps,
lock_hold_mean_ms, lock_hold_p95_ms
```

`lock_hold_mean_ms` și `lock_hold_p95_ms` se adaugă în M2 și au valori doar pentru V4; la celelalte variante sunt goale.

Datele brute se salvează separat în `results/raw/`, iar p95 se calculează pe setul unit al repetărilor, nu ca medie de p95:

| Fișier | Coloane |
|---|---|
| `raw/<run_id>.csv` | `thread, sequence, outcome, latency_ms`: fiecare transfer măsurat |
| `raw/<run_id>-windows.csv` | `window_ms`: fereastra de inconsistență a fiecărui transfer finalizat |
| `raw/<run_id>-inflight.csv` | `elapsed_ms, total_money, inflight_money`: eșantioanele luate în timpul rulării |
| `raw/<run_id>-events.csv` | `elapsed_ms, event`: evenimentele de rețea (`latency_on`, `outage_start`, `outage_end`), doar în scenariile `latency*` și `outage` |

Scenariul `crash` scrie un fișier separat, `recovery.csv`, un rând pe verificare (`runs.csv` rămâne neschimbat):

```
run_id, git_sha, timestamp, variant, scenario,
pending_at_start, inflight_money_at_start, money_missing_at_start,
time_to_consistency_ms, pending_left, money_lost, negative_balances
```

`time_to_consistency_ms` e gol dacă recuperarea nu a terminat în timpul de așteptare; o astfel de verificare pică poarta.

`run_id` are forma `<campanie>-<variantă>-<scenariu>-f<rată>-t<thread-uri>-p<pool>-rep<n>`, de exemplu `20261115T120000-V1-baseline-f0.10-t8-p10-rep2`.
