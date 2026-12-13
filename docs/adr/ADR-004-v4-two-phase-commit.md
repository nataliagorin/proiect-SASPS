# ADR-004: V4: Two-Phase Commit cu tranzacții pregătite PostgreSQL

- **Status:** propus
- **Autor:** Ștefan Alexia
- **Data:** 2026-12-13
- **Variantă:** V4, pachetul `twophase`, bean `V4`

## Context

V1, V2 și V3 rezolvă lipsa unei tranzacții comune între Alpha Bank și Beta Bank prin compensare: debitul face commit imediat, iar dacă un pas de după el pică, banii se pun la loc. Între debit și credit, banii sunt „în zbor”, iar fereastra de inconsistență (`finalized_at − created_at`) e metrica principală a studiului.

V4 e reperul opus: **consistență strictă**. Ambele bănci votează înainte să se facă ceva definitiv, deci banii nu sunt niciodată în zbor. Prețul e blocarea: rândurile și conturile rămân blocate între vot și commit. Vrem să măsurăm acest preț (ipoteza **H4**: 2PC are cel mai mic throughput la contenție și se comportă cel mai prost când cade o bancă) și să-l punem lângă fereastra de inconsistență a variantelor Saga.

V4 folosește același strat comun ca celelalte variante (`bank`, `FaultInjector`, antifrauda și auditul simulate) și trece aceeași suită de contract (`V4ContractTest`).

## Decizie

### Tranzacții pregătite native, nu un coordonator XA

PostgreSQL suportă 2PC prin `PREPARE TRANSACTION`, `COMMIT PREPARED` și `ROLLBACK PREPARED`. Ambele baze pornesc deja cu `max_prepared_transactions=100`.

Operațiile pe o tranzacție ținută deschisă până la `PREPARE` sunt în stratul comun, nu în `twophase` (regula din [contracts.md](../contracts.md)):

| Clasă (`bank`) | Rol |
|---|---|
| `PreparedTransactions` | `begin(bank, gid)`, `commitPrepared`, `rollbackPrepared`, `listPrepared`, `listPreparedOlderThan` |
| `PreparedBranch` | Partea unei bănci: `debitAndRecord` (sursa), `creditAndRecord` (destinația), `lockTimeout`, `prepare`. Închisă înainte de `prepare()`, face rollback. |
| `TransferSql.debitAndRecordCompleted` | Același SQL ca V1 (inserare cu `ON CONFLICT`, debit atomic), dar rândul din sursă se scrie direct `COMPLETED`, cu `finalized_at`. |

`@Transactional` nu știe să facă `PREPARE`, deci ramurile lucrează pe conexiuni JDBC directe, cu autocommit oprit.

### Fluxul

1. **Faza 1, sursa:** într-o tranzacție deschisă: rândul + debitul, apoi antifrauda, apoi `PREPARE TRANSACTION`.
2. **Faza 1, destinația:** rândul + creditul, apoi `PREPARE TRANSACTION`.
3. **Decizia:** se scrie `COMMIT` în jurnalul coordonatorului. Ăsta e punctul fără întoarcere.
4. **Faza 2:** `COMMIT PREPARED` pe ambele bănci.
5. **Auditul**, cu 3 încercări; nu anulează transferul.

Orice eroare înainte de decizie duce la `ROLLBACK PREPARED` pe ce a apucat să fie pregătit. Răspunsul e `FAILED_TECHNICAL` / `FAILED` (sau `REJECTED_FRAUD` / `FAILED` la antifraudă), fără niciun rând scris. Pentru respingerea de fraudă am adăugat în `common` `TransferResult.rejectedFraudBeforeCommit()`: la 2PC nu s-a făcut niciun debit, deci statusul corect e `FAILED`, nu `COMPENSATED`.

### Jurnalul coordonatorului și „presumed abort”

Tabelul `twophase_decision (idempotency_key, decision, decided_at)` din Alpha Bank (migrațiile `V4`, `V5`). **Prima decizie scrisă pentru o cheie rămâne valabilă** (`INSERT … ON CONFLICT DO NOTHING`, apoi citire).

- Coordonatorul propune `COMMIT`. Dacă găsește deja `ABORT`, face rollback.
- Recuperarea propune `ABORT`. Dacă găsește deja `COMMIT`, termină commit-ul.

Fără regula asta exista o cursă: recuperarea vede o tranzacție pregătită fără decizie și face rollback pe sursă, iar un coordonator lent scrie apoi `COMMIT` și face commit pe destinație. Rezultatul ar fi bani creați din nimic. Cu „primul câștigă”, cei doi nu pot decide diferit.

### Recuperarea: `TwoPhaseRecovery`

Rulează la fiecare `app.twophase.recovery.interval-ms` (1000 ms), doar dacă `app.twophase.recovery.enabled` (implicit `false`, ca să nu concureze cu `RecoveryJob` din V1). Ia tranzacțiile pregătite `v4.*` mai vechi de `app.twophase.recovery.stale-after-ms` (5000 ms), apoi:

- jurnalul are `COMMIT` → `COMMIT PREPARED`;
- altfel → scrie `ABORT` și face `ROLLBACK PREPARED`.

Tranzacțiile pregătite **supraviețuiesc restartului aplicației și al bazei**, deci recuperarea le găsește și după un crash.

### ID-ul tranzacției

`v4.<cheia în base64url>.<banca>`, de exemplu `v4.dHgtMQ.alpha`. Cheia se codifică pentru că poate conține orice caracter, iar gid-ul se scrie direct în comandă. Recuperarea reconstruiește cheia din gid ca să găsească decizia. Limita PostgreSQL e de 200 de caractere; o cheie prea lungă dă `FAILED_TECHNICAL` înainte de orice efect.

### Blocaje între cele două bănci

Un transfer Alpha → Beta și unul Beta → Alpha pe aceleași conturi se pot aștepta reciproc: fiecare ține lock-ul în banca lui (pregătită) și îl așteaptă pe al celuilalt în cealaltă bancă. PostgreSQL detectează deadlock-uri doar într-o singură bază, deci așteptarea ar fi infinită.

Fiecare ramură setează `SET LOCAL lock_timeout` (`app.twophase.lock-timeout-ms`, 2000 ms). Una dintre ramuri pică, transferul se anulează și lock-urile se eliberează.

### Locurile `FaultInjector`

| `FaultPoint` | Unde | Efect |
|---|---|---|
| `AFTER_DEBIT` | după `PREPARE` în sursă | rollback → `FAILED_TECHNICAL` |
| `FRAUD_TIMEOUT` | `SimulatedFraudCheckService`, înainte de `PREPARE` | rollback → `FAILED_TECHNICAL` |
| `AFTER_CREDIT` | după `PREPARE` în destinație | rollback pe ambele → `FAILED_TECHNICAL` |
| `DURING_COMPENSATION` | la fiecare încercare de `ROLLBACK PREPARED` | 3 încercări; epuizat → tranzacțiile rămân pregătite, `awaitingRecovery` |
| `AUDIT_FAILURE` | `SimulatedAuditService` | 3 încercări; transferul rămâne `COMPLETED` |

### Măsurători

- Rândul din sursă primește `finalized_at` în aceeași tranzacție, deci fereastra de inconsistență e aproape zero.
- `LockHoldRecorder` reține, pentru fiecare transfer cu commit, timpul de la primul `PREPARE` la ultimul `COMMIT PREPARED`. Benchmark-ul îl scrie în coloanele `lock_hold_mean_ms` și `lock_hold_p95_ms`.
- `LedgerService.countPendingTransfers()` numără și tranzacțiile pregătite, ca benchmark-ul să nu considere sistemul liniștit cât timp mai există tranzacții nerezolvate.

## Alternative considerate

- **Coordonator XA (Atomikos, Narayana) cu JTA.** Același protocol, dar cu o bibliotecă și un manager de tranzacții în plus, greu de pus lângă cele două `JpaTransactionManager` existente. `PREPARE TRANSACTION` ne dă direct comportamentul pe care vrem să-l măsurăm.
- **Jurnalul coordonatorului într-o a treia bază sau în memorie.** În memorie se pierde la crash. O a treia bază aduce încă un container. Alpha Bank e oricum participant, iar decizia se scrie cu autocommit, separat de ramura ei.
- **Antifrauda înainte de debit, în afara tranzacției.** Ar scurta timpul în care contul sursă e blocat. Am păstrat ordinea din celelalte variante (debit, apoi antifraudă), ca punctele de eroare să însemne același lucru peste tot.

## Consecințe

### Rezultate preliminare

Rulare scurtă, 1000 de transferuri, o repetare, baseline, pe baze curate:

| Variantă | Erori | Fire | Fereastră p95 | Latență p50 / p99 | Throughput | Lock hold medie / p95 |
|---|---|---|---|---|---|---|
| V1 | 0% | 8 | 2,9 ms | 3,3 / 4,4 ms | 2356 tps | – |
| V4 | 0% | 8 | 0,33 ms | 5,2 / 9,3 ms | 1432 tps | 3,7 / 5,3 ms |
| V1 | 10% | 8 | 2,5 ms | 2,7 / 52,9 ms | 1901 tps | – |
| V4 | 10% | 8 | 0,28 ms | 4,7 / 8,7 ms | 1747 tps | 3,5 / 3,9 ms |

- Fereastra de inconsistență e de ~10 ori mai mică decât la V1: costul se mută în timpul de blocare.
- Throughput-ul e cu 32% (1 fir) până la 39% (8 fire) mai mic, în direcția H4. Contenția (`contention`, Zipf) trebuie măsurată în campania completă.
- Sub erori, V4 pierde mai multe transferuri (27% `FAILED_TECHNICAL` față de 19% `COMPENSATED` la V1): orice eroare dinainte de decizie anulează tot, în timp ce V1 finalizează și după o eroare de după credit. În schimb p99 e mult mai mic, pentru că nu există compensări cu backoff.

### Limitări

- **Antifrauda ține lock-ul.** Contul sursă rămâne blocat cât durează verificarea antifraudă (inclusiv `app.fraud.latency-ms`).
- **Recuperarea e oprită implicit.** Orice profil cu `app.web.variant=V4` trebuie să seteze și `app.twophase.recovery.enabled=true`, altfel tranzacțiile rămase pregătite nu se mai rezolvă.
- **`max_prepared_transactions=100`.** Cu multe fire și multe tranzacții rămase pregătite, un `PREPARE` nou pică, iar transferul se anulează.
- **Jurnalul de decizii nu se curăță** decât prin `LedgerService.resetData()`.
- **Crash-ul e testat doar simulat** (tranzacții pregătite construite direct în teste). Un `kill -9` în mijlocul unei rulări face parte din scenariul `crash` al benchmark-ului.

### Pentru echipă

- `alpha_bank` folosește migrațiile `V4` și `V5`; următoarea migrație în Alpha e `V6`.
- `TransferResult.rejectedFraudBeforeCommit()` e nou în `common`.
- `LedgerService.resetData()` face întâi rollback la tranzacțiile rămase pregătite, altfel resetarea s-ar bloca pe lock-urile lor.
- Benchmark-ul: pentru V4, `--app.recovery.enabled=false --app.twophase.recovery.enabled=true --app.benchmark.quiescence-timeout-ms=11000`.
