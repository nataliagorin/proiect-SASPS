# Arhitectura

Aplicația este un singur serviciu Spring Boot care lucrează cu două baze de date PostgreSQL separate, câte una pentru fiecare bancă. Între cele două baze nu există nicio tranzacție comună.

```mermaid
flowchart TB
    client(["Client / Gatling"])
    runner(["BenchmarkRunner<br/>profil benchmark"])

    subgraph app["Aplicația Spring Boot · ro.saga.transfer"]
        direction TB

        web["<b>web</b><br/>POST /transfers · GET /health/banks"]
        variants["<b>TransferService</b><br/>V1 plain · V2 orchestration · V3 choreography · …"]
        metrics["<b>TransferMetrics</b><br/>timer transfer.duration"]

        subgraph shared["Strat comun (identic pentru toate variantele)"]
            direction LR
            banks["<b>Banks</b> → BankOperations<br/>debit · credit · refund · rânduri transfer"]
            fraud["<b>FraudCheckService</b><br/>simulat: latență, regulă, timeout"]
            audit["<b>AuditService</b><br/>simulat"]
            faults["<b>FaultInjector</b><br/>seed · rată · FaultPoint"]
            ledger["<b>LedgerService</b> · InvariantChecker"]
        end
    end

    subgraph docker["Docker Compose"]
        direction LR
        proxy["Toxiproxy<br/>:15432 · :15433<br/>(doar profil chaos)"]
        alphaDatabase[("alpha_bank<br/>PostgreSQL 17 · :5432")]
        betaDatabase[("beta_bank<br/>PostgreSQL 17 · :5433")]
    end

    client -->|HTTP| web
    web --> metrics
    runner --> metrics
    metrics --> variants
    variants --> banks
    variants --> fraud
    variants --> audit
    variants -.-> faults
    fraud -.-> faults
    audit -.-> faults
    runner --> ledger
    banks -->|JDBC| alphaDatabase
    banks -->|JDBC| betaDatabase
    ledger --> alphaDatabase
    ledger --> betaDatabase
    proxy -.-> alphaDatabase
    proxy -.-> betaDatabase
    alphaDatabase x--x|fără tranzacție comună| betaDatabase

    classDef entry fill:#e0f2fe,stroke:#0284c7,color:#0c4a6e
    classDef core fill:#ede9fe,stroke:#7c3aed,color:#3b0764
    classDef sim fill:#fef9c3,stroke:#ca8a04,color:#713f12
    classDef alphaNode fill:#dcfce7,stroke:#16a34a,color:#14532d
    classDef betaNode fill:#ffedd5,stroke:#ea580c,color:#7c2d12

    class client,runner,web entry
    class variants,metrics,banks,ledger core
    class fraud,audit,faults,proxy sim
    class alphaDatabase alphaNode
    class betaDatabase betaNode

    style shared fill:#f5f3ff,stroke:#7c3aed,color:#3b0764
    style docker fill:#f8fafc,stroke:#64748b,stroke-dasharray: 5 5
```

Liniile punctate sunt locurile unde se injectează erori: `FaultInjector` în cod, Toxiproxy în rețea.

## Fluxul V1 (Plain-Correct)

Cei cinci pași din [contracts.md](contracts.md), cu locurile de eșec. Aceeași logică o refac V2, V3 și V5 cu pattern-uri.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant V1 as PlainTransferService
    participant A as Alpha Bank
    participant F as FraudCheckService
    participant B as Beta Bank
    participant Au as AuditService

    C->>V1: transfer(request)
    V1->>V1: validare, idempotencyKey nou
    V1->>A: debitAndRecordPending (PENDING + debit, o tranzacție)
    Note over V1,A: FaultPoint AFTER_DEBIT
    V1->>F: check(request)
    Note over F: FRAUD_TIMEOUT sau REJECTED
    alt antifraudă respinge sau eroare
        V1->>A: compensate (refund + COMPENSATED, retry cu backoff)
        Note over V1,A: DURING_COMPENSATION → rămâne PENDING, îl preia RecoveryJob
        V1-->>C: REJECTED_FRAUD / COMPENSATED
    else aprobat
        V1->>B: creditOnce (rând + credit, idempotent)
        Note over V1,B: pivot · AFTER_CREDIT
        V1->>A: markCompleted (finalized_at)
        V1->>Au: record (retry, nu anulează transferul)
        Note over Au: AUDIT_FAILURE
        V1-->>C: COMPLETED
    end
```

## Fluxul V2 (Saga orchestrată · Command + State)

Varianta V2 (`OrchestratedTransferService`, bean `"V2"`) separă fluxul în pași **Command** (`TransferStep`) și o mașină de stări **State** (`TransferState`), conduse de `TransferOrchestrator`. Deciziile de design sunt documentate în [ADR-002](adr/ADR-002-v2-orchestrated-saga.md).

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant V2 as OrchestratedTransferService
    participant O as TransferOrchestrator
    participant S as TransferState
    participant A as Alpha Bank
    participant F as FraudCheckService
    participant B as Beta Bank
    participant Au as AuditService

    C->>V2: transfer(request)
    V2->>O: execute(request) [SagaContext]
    O->>S: Started.advance() → DebitStep
    S->>A: debitAndRecordPending (PENDING)
    Note over S,A: FaultPoint AFTER_DEBIT
    O->>S: Debited.advance() → FraudCheckStep
    S->>F: check(request)
    Note over F: FRAUD_TIMEOUT sau REJECTED
    alt eroare sau respingere înainte de pivot
        O->>S: Compensating.advance() → DebitStep.compensate()
        S->>A: compensate (retry cu backoff, DURING_COMPENSATION)
        Note over S,A: retry epuizat → AwaitingRecovery (OrchestratorRecovery)
        O-->>V2: Compensated / AwaitingRecovery
        V2-->>C: REJECTED_FRAUD / COMPENSATED / FAILED_TECHNICAL
    else aprobat
        O->>S: FraudApproved.advance() → CreditStep (pivot)
        S->>B: creditOnce (idempotent)
        Note over S,B: AFTER_CREDIT → verifică target.findTransfer(key)
        O->>S: Credited.advance() → CompleteStep + AuditStep
        S->>A: markCompleted (finalized_at)
        S->>Au: record (AUDIT_FAILURE nu anulează transferul)
        O-->>V2: Completed
        V2-->>C: COMPLETED
    end
```

## Fluxul V3 (Saga coreografiată)

Același flux ca V1, dar fără coordonator: fiecare participant reacționează la un eveniment de pe bus și publică următorul. Deciziile sunt în [ADR-003](adr/ADR-003-v3-choreographed-saga.md).

```mermaid
sequenceDiagram
    autonumber
    participant C as Apelant
    participant S as ChoreographedTransferService
    participant Bus as TransferEventBus
    participant Src as SourceBank
    participant F as Fraud
    participant Tgt as TargetBank
    participant Au as Audit

    C->>S: transfer(request)
    S->>S: CompletableFuture per idempotencyKey
    S->>Bus: TransferRequested
    Bus->>Src: TransferRequested
    Src->>Src: debitAndRecordPending
    alt fonduri insuficiente sau bancă indisponibilă
        Src->>Bus: DebitFailed
        Bus->>S: DebitFailed
        S-->>C: REJECTED_INSUFFICIENT_FUNDS / FAILED_TECHNICAL
    else debit reușit
        Src->>Bus: Debited
        Bus->>F: Debited
        Note over F: AFTER_DEBIT · FRAUD_TIMEOUT
        opt aprobat
            F->>Bus: FraudApproved
            Bus->>Tgt: FraudApproved
            Tgt->>Tgt: creditOnce (pivot)
        end
        alt credit reușit
            Tgt->>Bus: Credited
            Bus->>Src: Credited
            Note over Src: AFTER_CREDIT · markCompleted (3 încercări)
            Src->>Bus: Completed
            Bus->>Au: Completed
            Note over Au: AUDIT_FAILURE · 3 încercări
            Au->>Bus: Audited
            Bus->>S: Audited
            S-->>C: COMPLETED
        else FraudRejected sau CreditFailed
            Bus->>Src: FraudRejected / CreditFailed
            Src->>Src: verifică creditul în destinație, apoi refund cu retry
            Note over Src: DURING_COMPENSATION
            Src->>Bus: Compensated
            Bus->>S: Compensated
            S-->>C: REJECTED_FRAUD / COMPENSATED
        else compensare sau finalizare epuizată
            Src->>Bus: RecoveryNeeded (sau TargetBank, dacă destinația e nesigură)
            Bus->>S: RecoveryNeeded
            S-->>C: FAILED_TECHNICAL · PENDING (awaitingRecovery)
        end
    end
    opt niciun eveniment final în 2500 ms
        S->>Src: findTransfer(key)
        S-->>C: rezultatul din rând (PENDING → awaitingRecovery)
    end
```

Toate evenimentele unui transfer rulează pe același fir al bus-ului, ales după hash-ul cheii, deci se procesează în ordine și nu se suprapun. Apelantul primește rezultatul abia după audit, ca la V1. Timeout-ul de 2500 ms e doar o plasă de siguranță. Rândurile rămase `PENDING` le preia `ChoreographyReplay` după 5000 ms: dacă destinația are creditul, publică `Credited`, altfel `ReplayCompensationRequested`.

## Fluxul V4 (Two-Phase Commit)

Referința de consistență strictă: ambele bănci își pregătesc tranzacția locală (`PREPARE TRANSACTION`), decizia se scrie în jurnalul coordonatorului, apoi ambele fac `COMMIT PREPARED`. Nu există compensare și nici bani în zbor; în schimb rândurile și conturile rămân blocate între `PREPARE` și `COMMIT`. Deciziile sunt în [ADR-004](adr/ADR-004-v4-two-phase-commit.md).

```mermaid
sequenceDiagram
    autonumber
    participant C as Apelant
    participant V4 as TwoPhaseTransferService
    participant Src as Banca sursă
    participant F as Fraud
    participant Tgt as Banca destinație
    participant Log as twophase_decision (Alpha)
    participant Au as Audit

    C->>V4: transfer(request)
    V4->>Src: rândul există deja? (replay)
    alt există
        V4-->>C: același rezultat (COMPLETED)
    else transfer nou
        rect rgba(120, 120, 120, 0.12)
            Note over V4,Tgt: Faza 1: votul (lock_timeout 2000 ms pe fiecare ramură)
            V4->>Src: BEGIN · rând COMPLETED + debit
            alt fonduri insuficiente
                V4->>Src: rollback
                V4-->>C: REJECTED_INSUFFICIENT_FUNDS
            end
            V4->>F: check(request), cu tranzacția sursei încă deschisă
            Note over F: FRAUD_TIMEOUT
            alt respins
                V4->>Src: rollback
                V4-->>C: REJECTED_FRAUD · FAILED
            end
            V4->>Src: PREPARE TRANSACTION 'v4.(cheie).(sursa)'
            Note over V4: AFTER_DEBIT
            V4->>Tgt: BEGIN · rând + credit
            V4->>Tgt: PREPARE TRANSACTION 'v4.(cheie).(destinația)'
            Note over V4: AFTER_CREDIT
        end
        alt eroare înainte de decizie
            V4->>Src: ROLLBACK PREPARED (3 încercări)
            V4->>Tgt: ROLLBACK PREPARED, dacă a fost pregătită
            Note over V4: DURING_COMPENSATION
            V4-->>C: FAILED_TECHNICAL · FAILED, nimic scris
        else rollback epuizat
            V4-->>C: FAILED_TECHNICAL · PENDING (awaitingRecovery)
        else ambele pregătite
            V4->>Log: decide(cheie, COMMIT), prima decizie câștigă
            alt jurnalul are deja ABORT (recuperarea a fost mai rapidă)
                V4->>Src: ROLLBACK PREPARED
                V4->>Tgt: ROLLBACK PREPARED
                V4-->>C: FAILED_TECHNICAL · FAILED
            else COMMIT
                rect rgba(120, 120, 120, 0.12)
                    Note over V4,Tgt: Faza 2
                    V4->>Src: COMMIT PREPARED
                    V4->>Tgt: COMMIT PREPARED
                end
                V4->>V4: LockHoldRecorder: PREPARE sursă → ultimul COMMIT
                V4->>Au: record (3 încercări, AUDIT_FAILURE)
                V4-->>C: COMPLETED
            end
        end
    end
```

Tranzacțiile rămase pregătite (crash, eroare la commit, rollback epuizat) le preia `TwoPhaseRecovery`, dacă `app.twophase.recovery.enabled` e pornit:

```mermaid
sequenceDiagram
    participant R as TwoPhaseRecovery
    participant DB as pg_prepared_xacts (fiecare bancă)
    participant Log as twophase_decision (Alpha)

    loop la fiecare 1000 ms
        R->>DB: tranzacții v4.* pregătite de peste 5000 ms
        loop pentru fiecare gid
            R->>R: cheia = decodează(gid)
            R->>Log: decide(cheie, ABORT), prima decizie câștigă
            alt decizia e COMMIT
                R->>DB: COMMIT PREPARED gid
            else decizia e ABORT (presumed abort)
                R->>DB: ROLLBACK PREPARED gid
            end
        end
    end
```

Cât timp o tranzacție e pregătită, modificările ei nu sunt vizibile în `transfer` sau `account`, dar conturile atinse rămân blocate. Un alt transfer pe ele așteaptă până la `lock_timeout`, apoi pică. Tranzacțiile pregătite supraviețuiesc și restartului aplicației și al bazei.

## Problema fără coordonare

De ce e nevoie de compensare, idempotență și recuperare: fără ele, o bancă care nu răspunde după debit lasă banii „în aer”. Scenariul e demonstrat de `NoCoordinationDemoTest`, nu e o variantă de benchmark.

```mermaid
sequenceDiagram
    participant S as Serviciu fără coordonare
    participant A as Alpha Bank
    participant B as Beta Bank

    S->>A: debit 100 lei (commit)
    Note over A: sold −100
    S-xB: credit 100 lei
    Note over B: nu răspunde / aplicația cade
    Note over A,B: suma totală: 199.900 lei în loc de 200.000<br/>nimeni nu mai știe de cei 100 lei
```

## Componente

| Componentă | Pachet | Rol |
|---|---|---|
| `BankHealthController` | `web` | Expune `GET /health/banks`: 200 dacă ambele bănci răspund, 503 altfel. |
| `BankHealthService` | `bank` | Verifică conexiunea la fiecare bancă. |
| `AlphaBankDataSourceConfig`, `BetaBankDataSourceConfig` | `config` | Câte un DataSource, Flyway, EntityManagerFactory și TransactionManager pentru fiecare bancă. |
| `BankPersistenceFactory` | `config` | Construiește componentele de persistență comune celor două bănci. |
| `AlphaBankAccount`, `AlphaBankAccountRepository` | `bank.alpha` | Entitatea și repository-ul pentru conturile Alpha Bank. |
| `BetaBankAccount`, `BetaBankAccountRepository` | `bank.beta` | Entitatea și repository-ul pentru conturile Beta Bank. |
| `Banks`, `BankOperations` | `bank` | Operațiile pe solduri și pe rândurile din `transfer`, comune tuturor variantelor. |
| `LedgerService`, `InvariantChecker` | `bank` | Suma totală, banii în zbor, fereastra de inconsistență, regulile I1–I3. |
| `SimulatedFaultInjector` | `fault` | Erori cu probabilitate `app.fault.rate` pe `FaultPoint`-urile din `app.fault.points`, reproductibile cu `app.fault.seed`. |
| `SimulatedFraudCheckService` | `fraud` | Respinge peste `app.fraud.max-amount` sau din `app.fraud.blocked-accounts`; latență `app.fraud.latency-ms`; timeout prin `FRAUD_TIMEOUT`. |
| `SimulatedAuditService` | `audit` | Pică la `AUDIT_FAILURE`, altfel numără înregistrările. |
| `TransferMetrics` | `observability` | Învelește orice `TransferService` cu timer-ul `transfer.duration` (etichete `variant`, `outcome`). |
| `PlainTransferService` | `plain` | Implementarea baseline V1 a `TransferService`: flux procedural în 5 pași, verificare antifraudă, credit idempotent, compensare cu backoff. |
| `RecoveryJob` | `plain` | Job `@Scheduled` pentru reconcilierea transferurilor `PENDING` vechi pe baza existenței creditului în destinație. |
| `OrchestratedTransferService`, `TransferOrchestrator` | `orchestration` | Implementarea V2 (`@Service("V2")`): Saga orchestrată care conduce pașii Command prin tranzițiile de stare State. |
| `TransferStep`, `DebitStep`, `FraudCheckStep`, `CreditStep`, `CompleteStep`, `AuditStep` | `orchestration.steps` | Obiectele Command pentru cei 5 pași ai transferului (`execute`, `compensate`, `kind`). |
| `TransferState`, `Started` … `AwaitingRecovery`, `Failed` | `orchestration.state` | Stările singleton ale mașinii de stări V2 (tranziții normale, regula pivot, compensare). |
| `OrchestratorRecovery` | `orchestration` | Recuperare V2 controlată de `app.orchestration.recovery.enabled` (implicit `false`): reconstruiește `SagaContext` și reia din `Credited` sau `Compensating`. |
| `TwoPhaseTransferService` | `twophase` | Implementarea V4 (`@Service("V4")`): coordonatorul 2PC, cu faza de vot pe ambele bănci, decizia în jurnal și faza de commit. |
| `DecisionLog` | `twophase` | Jurnalul coordonatorului (`twophase_decision` în Alpha): prima decizie scrisă pentru o cheie, `COMMIT` sau `ABORT`, rămâne valabilă. |
| `TwoPhaseRecovery` | `twophase` | Recuperare V4 controlată de `app.twophase.recovery.enabled` (implicit `false`): finalizează sau anulează tranzacțiile `v4.*` rămase pregătite (presumed abort). |
| `TransactionIds`, `LockHoldRecorder` | `twophase` | ID-urile tranzacțiilor pregătite (`v4.<cheie base64url>.<banca>`); timpul de blocare al fiecărui transfer, citit de benchmark. |
| `PreparedTransactions`, `PreparedBranch` | `bank` | Tranzacții locale ținute deschise până la `PREPARE TRANSACTION`, plus `COMMIT` / `ROLLBACK PREPARED`, refolosind SQL-ul din `TransferSql` și `AccountSql`. |
| `TransferController` | `web` | Expune `POST /transfers` și `GET /transfers/{idempotencyKey}`, învelind execuția cu `TransferMetrics`. |
| `BenchmarkRunner`, `BenchmarkCampaign` | `benchmark` | Doar cu profilul `benchmark`: rulează matricea din `app.benchmark.*`, apoi oprește aplicația; cod de ieșire 1 dacă o rulare pică poarta I1–I3. |
| `BenchmarkEngine` | `benchmark` | O rulare: configurează erorile, `resetData()`, warmup, quiescence, încă un reset, sarcina măsurată cu eșantionare, quiescence, invarianți. |
| `WorkloadGenerator`, `LoadExecutor` | `benchmark` | Transferurile fiecărui thread, generate înainte de cronometru din seed, repetare și thread (uniform sau Zipf); thread-uri `benchmark-N` pornite simultan, cronometrate cu `System.nanoTime()`. |
| `InFlightSampler`, `QuiescenceAwaiter` | `benchmark` | Banii în zbor la interval fix; așteptarea până nu mai e niciun `PENDING`. |
| `BenchmarkOutput`, `CsvResultWriter`, `RawDataWriter`, `EnvironmentReport` | `benchmark` | `results/runs.csv`, `results/raw/`, `results/environment.json`. |

## Decizii

- **Două baze de date separate.** Simulează două bănci independente. Fiecare bancă are propriul server PostgreSQL în `docker-compose.yml`.
- **Persistență separată per bancă.** Fiecare bancă are propriul `EntityManagerFactory`, `TransactionManager` și propriile migrații Flyway (`db/migration/alpha_bank`, `db/migration/beta_bank`), rulate automat la pornire. Auto-configurarea Spring Boot pentru DataSource, JPA și Flyway este dezactivată, fiindcă funcționează doar cu o singură bază.
- **Schema gestionată de Flyway.** Hibernate doar validează că entitățile corespund schemei (`ddl-auto=validate`).
- **Fără `@Primary`.** Orice tranzacție trebuie să numească explicit banca pe care lucrează, de exemplu `@Transactional(AlphaBankDataSourceConfig.TRANSACTION_MANAGER)`.
- **Prepared transactions activate.** Ambele servere PostgreSQL pornesc cu `max_prepared_transactions=100`, necesar pentru `PREPARE TRANSACTION`.
- **Detectare rapidă a unei bănci căzute.** Timeout-ul de conexiune Hikari este de 3 secunde, configurabil per bancă în `application.yml`.
- **Pool configurabil.** `maximum-pool-size` (implicit 10) se setează per bancă și e factor experimental.
- **Erori reproductibile.** Fiecare thread are propriul `Random`, cu seed din `app.fault.seed` și numele thread-ului. Cu același seed și aceleași nume de thread-uri, erorile apar în aceleași locuri. Benchmark-ul poate schimba configurația între rulări cu `reconfigure(...)`.
- **Erori de rețea cu Toxiproxy.** `docker-compose.chaos.yml` pune un proxy în fața fiecărei bănci (`15432`, `15433`, API pe `8474`). Aplicația trece prin el doar cu profilul `chaos`.

## Ce urmează

Varianta V1 Plain-Correct este complet implementată în pachetul `plain` și acoperită de teste de integrare, concurență și anduranță. Benchmark-ul (pachetul `benchmark`, `scripts/run-m1.sh`, `analysis/`) măsoară orice bean `TransferService` după nume, deci o variantă nouă intră în comparație adăugând-o în `app.benchmark.variants`. Urmează variantele cu design patterns pentru M2 și M3 (Saga cu orchestrare în `orchestration`, Saga cu coreografie în `choreography`, 2PC în `twophase` și Workflow Temporal). Pentru anti-pattern-ul shared database va fi adăugat un al treilea container PostgreSQL.
