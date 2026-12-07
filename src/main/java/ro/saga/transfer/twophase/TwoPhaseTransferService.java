package ro.saga.transfer.twophase;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ro.saga.transfer.bank.AccountNotFoundException;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.DuplicateTransferException;
import ro.saga.transfer.bank.InsufficientFundsException;
import ro.saga.transfer.bank.PreparedBranch;
import ro.saga.transfer.bank.PreparedTransactions;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.FraudCheckService;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferService;
import ro.saga.transfer.common.TransferStatus;

import java.time.Duration;
import java.util.Optional;

/**
 * V4 Two-Phase Commit: both banks prepare their local transaction, the decision is logged, then both commit.
 * Nothing is ever compensated; instead, rows and accounts stay locked between PREPARE and COMMIT PREPARED.
 */
@Service("V4")
public class TwoPhaseTransferService implements TransferService {

    private static final Logger log = LoggerFactory.getLogger(TwoPhaseTransferService.class);
    private static final int ATTEMPTS = 3;

    private final PreparedTransactions prepared;
    private final Banks banks;
    private final DecisionLog decisions;
    private final FaultInjector faults;
    private final FraudCheckService fraud;
    private final AuditService audit;
    private final LockHoldRecorder lockHolds;
    private final Duration lockTimeout;

    @Autowired
    public TwoPhaseTransferService(
            PreparedTransactions prepared,
            Banks banks,
            DecisionLog decisions,
            FaultInjector faults,
            FraudCheckService fraud,
            AuditService audit,
            LockHoldRecorder lockHolds,
            @Value("${app.twophase.lock-timeout-ms:2000}") long lockTimeoutMs) {
        this.prepared = prepared;
        this.banks = banks;
        this.decisions = decisions;
        this.faults = faults;
        this.fraud = fraud;
        this.audit = audit;
        this.lockHolds = lockHolds;
        this.lockTimeout = Duration.ofMillis(lockTimeoutMs);
    }

    @Override
    public TransferResult transfer(TransferRequest request) {
        Optional<TransferResult> replay = replay(request);
        if (replay.isPresent()) {
            return replay.get();
        }
        String sourceGid;
        String targetGid;
        try {
            sourceGid = TransactionIds.of(request.idempotencyKey(), request.fromBank());
            targetGid = TransactionIds.of(request.idempotencyKey(), request.toBank());
        } catch (IllegalArgumentException e) {
            return TransferResult.failedBeforeDebit("Idempotency key too long for two-phase commit");
        }

        // Phase 1, source bank: debit and fraud check inside one open transaction, then PREPARE.
        long transferId;
        try (PreparedBranch source = prepared.begin(request.fromBank(), sourceGid)) {
            source.lockTimeout(lockTimeout);
            transferId = source.debitAndRecord(request);
            if (fraud.check(request) == FraudDecision.REJECTED) {
                return TransferResult.rejectedFraudBeforeCommit();
            }
            source.prepare();
        } catch (InsufficientFundsException e) {
            return TransferResult.rejectedInsufficientFunds();
        } catch (DuplicateTransferException e) {
            return replay(request).orElseGet(() -> TransferResult.failedBeforeDebit("Transfer already in progress"));
        } catch (AccountNotFoundException e) {
            throw e;
        } catch (RuntimeException e) {
            return TransferResult.failedBeforeDebit(reason(e));
        }
        long lockStart = System.nanoTime();

        try {
            faults.maybeFail(FaultPoint.AFTER_DEBIT);
        } catch (RuntimeException e) {
            return abort(request, sourceGid, null, transferId, reason(e));
        }

        // Phase 1, destination bank.
        try (PreparedBranch target = prepared.begin(request.toBank(), targetGid)) {
            target.lockTimeout(lockTimeout);
            if (!target.creditAndRecord(request)) {
                return abort(request, sourceGid, null, transferId, "Destination already has this transfer");
            }
            target.prepare();
        } catch (AccountNotFoundException e) {
            abort(request, sourceGid, null, transferId, e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            return abort(request, sourceGid, null, transferId, reason(e));
        }

        try {
            faults.maybeFail(FaultPoint.AFTER_CREDIT);
        } catch (RuntimeException e) {
            return abort(request, sourceGid, targetGid, transferId, reason(e));
        }

        // The decision is the point of no return: once COMMIT is logged, recovery finishes the commit.
        DecisionLog.Decision decision;
        try {
            decision = decisions.decide(request.idempotencyKey(), DecisionLog.Decision.COMMIT);
        } catch (RuntimeException e) {
            return abort(request, sourceGid, targetGid, transferId, reason(e));
        }
        if (decision == DecisionLog.Decision.ABORT) {
            return abort(request, sourceGid, targetGid, transferId, "Aborted by recovery");
        }

        // Phase 2.
        try {
            prepared.commitPrepared(request.fromBank(), sourceGid);
            prepared.commitPrepared(request.toBank(), targetGid);
        } catch (RuntimeException e) {
            log.warn("Commit of transfer {} not finished, left to recovery: {}", transferId, reason(e));
            return TransferResult.awaitingRecovery(transferId, "Commit not finished: " + reason(e));
        }
        lockHolds.record(Duration.ofNanos(System.nanoTime() - lockStart));

        recordAuditWithRetry(transferId);
        return TransferResult.completed(transferId);
    }

    // Rolls back whatever was prepared. If that keeps failing, the transactions stay prepared for recovery.
    private TransferResult abort(
            TransferRequest request, String sourceGid, String targetGid, long transferId, String reason) {
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                faults.maybeFail(FaultPoint.DURING_COMPENSATION);
                rollbackIfPrepared(request.fromBank(), sourceGid);
                if (targetGid != null) {
                    rollbackIfPrepared(request.toBank(), targetGid);
                }
                return TransferResult.failedBeforeDebit(reason);
            } catch (RuntimeException e) {
                log.warn("Rollback attempt {} failed for transfer {}: {}", attempt, transferId, reason(e));
            }
        }
        log.error("Rollback of transfer {} failed {} times; leaving it prepared for recovery", transferId, ATTEMPTS);
        return TransferResult.awaitingRecovery(transferId, reason);
    }

    private void rollbackIfPrepared(Bank bank, String gid) {
        if (prepared.listPrepared(bank, gid).contains(gid)) {
            prepared.rollbackPrepared(bank, gid);
        }
    }

    private Optional<TransferResult> replay(TransferRequest request) {
        Optional<TransferRecord> existing = banks.of(request.fromBank()).findTransfer(request.idempotencyKey());
        return existing.map(row -> row.status() == TransferStatus.COMPLETED
                ? TransferResult.completed(row.id())
                : TransferResult.failedBeforeDebit("Transfer already exists with status " + row.status()));
    }

    private void recordAuditWithRetry(long transferId) {
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                audit.record(transferId, TransferOutcome.COMPLETED);
                return;
            } catch (RuntimeException e) {
                log.warn("Audit attempt {} failed for transfer {}: {}", attempt, transferId, reason(e));
            }
        }
        log.error("Audit failed {} times for transfer {}; the transfer stays completed", ATTEMPTS, transferId);
    }

    private static String reason(RuntimeException e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
}
