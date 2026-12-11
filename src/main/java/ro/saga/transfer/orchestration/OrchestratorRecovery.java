package ro.saga.transfer.orchestration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferStatus;
import ro.saga.transfer.orchestration.state.Compensating;
import ro.saga.transfer.orchestration.state.Credited;
import ro.saga.transfer.orchestration.state.TransferState;

import java.time.Duration;
import java.util.List;

/**
 * Reconciles stale PENDING transfers for V2 by reconstructing a {@link SagaContext}
 * and resuming the {@link TransferOrchestrator} state machine from {@link Credited} or {@link Compensating}.
 */
@Component
public class OrchestratorRecovery {

    private static final Logger log = LoggerFactory.getLogger(OrchestratorRecovery.class);

    private final Banks banks;
    private final TransferOrchestrator recoveryOrchestrator;
    private final boolean enabled;
    private final Duration staleAfter;

    public OrchestratorRecovery(
            Banks banks,
            AuditService audit,
            @Value("${app.orchestration.recovery.enabled:false}") boolean enabled,
            @Value("${app.orchestration.recovery.stale-after-ms:5000}") long staleAfterMs,
            @Value("${app.compensation.max-attempts:3}") int maxCompensationAttempts,
            @Value("${app.compensation.backoff-ms:50}") long compensationBackoffMs) {
        this.banks = banks;
        this.recoveryOrchestrator = new TransferOrchestrator(
                banks,
                FaultInjector.NONE,
                request -> FraudDecision.APPROVED,
                audit,
                maxCompensationAttempts,
                compensationBackoffMs);
        this.enabled = enabled;
        this.staleAfter = Duration.ofMillis(staleAfterMs);
    }

    public boolean isEnabled() {
        return enabled;
    }

    @Scheduled(fixedDelayString = "${app.orchestration.recovery.interval-ms:1000}")
    public void run() {
        if (enabled) {
            recover(staleAfter);
        }
    }

    /**
     * Resolves every PENDING transfer older than {@code age} across both banks.
     * Returns how many transfers reached a terminal state.
     */
    public int recover(Duration age) {
        int resolved = 0;
        for (Bank sourceBank : Bank.values()) {
            Bank targetBank = (sourceBank == Bank.ALPHA) ? Bank.BETA : Bank.ALPHA;
            BankOperations source = banks.of(sourceBank);
            BankOperations target = banks.of(targetBank);

            List<TransferRecord> stale = source.findPendingOlderThan(age);
            for (TransferRecord row : stale) {
                if (reconcileOne(row, sourceBank, targetBank, source, target)) {
                    resolved++;
                }
            }
        }
        return resolved;
    }

    private boolean reconcileOne(
            TransferRecord row,
            Bank sourceBank,
            Bank targetBank,
            BankOperations source,
            BankOperations target) {
        try {
            TransferRequest request = new TransferRequest(
                    row.idempotencyKey(), sourceBank, row.fromAccount(), targetBank, row.toAccount(), row.amount());
            SagaContext context = new SagaContext(request, source, target);
            context.transferId(row.id());
            context.recordExecuted(recoveryOrchestrator.debitStep());

            TransferState resumeState;
            if (target.findTransfer(row.idempotencyKey()).isPresent()) {
                resumeState = Credited.INSTANCE;
            } else {
                String reason = (row.failureReason() != null && !row.failureReason().isBlank())
                        ? row.failureReason()
                        : "Recovered: no credit on " + targetBank.displayName();
                context.failureReason(reason);
                resumeState = Compensating.INSTANCE;
            }

            TransferResult result = recoveryOrchestrator.executeFrom(resumeState, context);
            if (result.status() != TransferStatus.PENDING) {
                log.info("OrchestratorRecovery: resolved transfer {} ({}) to {}",
                        row.id(), row.idempotencyKey(), result.status());
                return true;
            }
            return false;
        } catch (RuntimeException e) {
            log.error("OrchestratorRecovery: failed to reconcile transfer {} ({}): {}",
                    row.id(), row.idempotencyKey(), e.getMessage());
            return false;
        }
    }
}
