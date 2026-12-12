# ADR-002: Varianta V2 — Saga orchestrată cu Command și State

- **Status:** Acceptat
- **Autor:** Gorin Natalia
- **Data:** 2026-12-12
- **Pachet:** `ro.saga.transfer.orchestration` (bean `"V2"`)

## Context

Varianta de referință V1 (`PlainTransferService`) implementează transferul procedural într-o singură clasă cu 17 dependențe directe. Pentru Milestone 2 vrem să evaluăm impactul separării responsabilităților printr-un coordonator explicit folosind design pattern-urile **Command** și **State**, păstrând exact aceleași garanții de integritate financiară (I1–I6) și un overhead de latență sub 10% față de V1 (ipoteza **H3**).

## Decizie

1. **Pașii ca obiecte Command (`TransferStep`, `StepKind`).**
   Fiecare etapă a transferului (`DebitStep`, `FraudCheckStep`, `CreditStep`, `CompleteStep`, `AuditStep`) implementează interfața `TransferStep` cu `execute(SagaContext)`, `compensate(SagaContext)` și `kind()` (`COMPENSABLE`, `PIVOT`, `RETRIABLE`, `NO_EFFECT`). `DebitStep.compensate()` declanșează `FaultPoint.DURING_COMPENSATION` (regula D6).
2. **Starea transferului ca obiecte State (`TransferState`).**
   Tranzițiile sunt modelate explicit prin stările `Started`, `Debited`, `FraudApproved`, `Credited`, `Compensating`, `Completed`, `Compensated`, `AwaitingRecovery` și `Failed`.
   - Fiecare stare este implementată ca **singleton fără stare proprie (`INSTANCE`)**, iar datele per transfer circulă în `SagaContext`. Astfel evităm alocările per pas și menținem overhead-ul minim (H3).
   - Tranzițiile invalide (ex. `advance()` din stare terminală sau `toResult()` din stare neterminală) aruncă `IllegalStateException`.
3. **Regula pivotului în `FraudApproved`.**
   Dacă `CreditStep` aruncă o excepție (inclusiv `FaultPoint.AFTER_CREDIT`), starea `FraudApproved` verifică existența transferului în banca destinație (`target.findTransfer(key)`) înainte de a decide tranziția:
   - dacă există → tranziție spre `Credited` (nu se compensează, evitând crearea de bani din nimic);
   - dacă nu există → tranziție spre `Compensating`;
   - dacă banca destinație nu răspunde la verificare → tranziție spre `AwaitingRecovery` (rămâne `PENDING`).
4. **Compensare și recuperare dedicate (`OrchestratorRecovery`).**
   - `TransferOrchestrator` rulează compensările pașilor `COMPENSABLE` în ordine inversă, cu backoff exponențial (`app.compensation.max-attempts`, `app.compensation.backoff-ms`).
   - `OrchestratorRecovery` este un mecanism separat de `RecoveryJob` (D3), controlat de flag-ul `app.orchestration.recovery.enabled` (implicit `false`, D4). Pentru fiecare rând `PENDING` vechi, reconstruiește `SagaContext` și reia mașina de stări `TransferOrchestrator` din `Credited` sau `Compensating`.
5. **Idempotență concurentă (I4).**
   La `DuplicateTransferException`, orchestratorul interoghează transferul existent și așteaptă scurt dacă acesta este încă `PENDING` pe un alt thread, returnând tuturor apelanților rezultatul terminal.

## Consecințe

- **Pozitive:**
  - Fiecare pas și fiecare stare are o responsabilitate unică și metode scurte, testabile unitar (`TransferStateTest`).
  - Adăugarea unui pas nou (ex. comision în M3, ipotezele H6/H9) se izolează într-un nou `TransferStep` și o stare dedicată, fără a rescrie logica de retry/compensare din orchestrator.
  - Recuperarea refolosește exact aceleași stări (`Credited`, `Compensating`) ca fluxul principal.
- **Compromisuri:**
  - Crește numărul de clase în pachetul `orchestration` față de V1 (ipoteza H8).
  - Un strat suplimentar de indirecție (`State` → `Step` → `BankOperations`), a cărui influență asupra latenței p50/p95/p99 va fi măsurată în campania M2 (H3).
