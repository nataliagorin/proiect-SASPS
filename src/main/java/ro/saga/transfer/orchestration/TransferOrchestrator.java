package ro.saga.transfer.orchestration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FraudCheckService;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferStatus;
import ro.saga.transfer.orchestration.state.AwaitingRecovery;
import ro.saga.transfer.orchestration.state.Compensated;
import ro.saga.transfer.orchestration.state.Completed;
import ro.saga.transfer.orchestration.state.Failed;
import ro.saga.transfer.orchestration.state.Started;
import ro.saga.transfer.orchestration.state.TransferState;
import ro.saga.transfer.orchestration.steps.AuditStep;
import ro.saga.transfer.orchestration.steps.CompleteStep;
import ro.saga.transfer.orchestration.steps.CreditStep;
import ro.saga.transfer.orchestration.steps.DebitStep;
import ro.saga.transfer.orchestration.steps.FraudCheckStep;

import java.util.Optional;

/**
 * Coordinates the transfer saga by driving {@link TransferState} transitions across the five steps.
 */
public class TransferOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(TransferOrchestrator.class);
    private static final int DUPLICATE_POLL_ATTEMPTS = 20;
    private static final long DUPLICATE_POLL_INTERVAL_MS = 50L;
    private static final String FRAUD_REASON = "Rejected by the fraud check";

    private final Banks banks;
    private final FaultInjector faults;
    private final TransferStep debitStep;
    private final TransferStep fraudCheckStep;
    private final TransferStep creditStep;
    private final TransferStep completeStep;
    private final TransferStep auditStep;
    private final int maxCompensationAttempts;
    private final long compensationBackoffMs;

    public TransferOrchestrator(
            Banks banks,
            FaultInjector faults,
            FraudCheckService fraud,
            AuditService audit,
            int maxCompensationAttempts,
            long compensationBackoffMs) {
        this.banks = banks;
        this.faults = faults;
        this.debitStep = new DebitStep(faults);
        this.fraudCheckStep = new FraudCheckStep(fraud);
        this.creditStep = new CreditStep();
        this.completeStep = new CompleteStep();
        this.auditStep = new AuditStep(audit);
        this.maxCompensationAttempts = Math.max(1, maxCompensationAttempts);
        this.compensationBackoffMs = Math.max(0L, compensationBackoffMs);
    }

    public TransferResult execute(TransferRequest request) {
        SagaContext context = new SagaContext(request, banks.of(request.fromBank()), banks.of(request.toBank()));
        return executeFrom(Started.INSTANCE, context);
    }

    public TransferResult executeFrom(TransferState initialState, SagaContext context) {
        TransferState state = initialState;
        while (!state.isTerminal()) {
            state = state.advance(context, this);
        }
        return state.toResult(context);
    }

    public FaultInjector faults() {
        return faults;
    }

    public TransferStep debitStep() {
        return debitStep;
    }

    public TransferStep fraudCheckStep() {
        return fraudCheckStep;
    }

    public TransferStep creditStep() {
        return creditStep;
    }

    public TransferStep completeStep() {
        return completeStep;
    }

    public TransferStep auditStep() {
        return auditStep;
    }

    /**
     * Runs compensation in reverse order for all executed compensable steps with bounded exponential backoff.
     */
    public boolean compensateWithRetry(SagaContext context) {
        while (!context.executedCompensableSteps().isEmpty()) {
            TransferStep step = context.executedCompensableSteps().peek();
            if (!retryCompensation(step, context)) {
                return false;
            }
            context.executedCompensableSteps().pop();
        }
        return true;
    }

    private boolean retryCompensation(TransferStep step, SagaContext context) {
        long delayMs = compensationBackoffMs;
        for (int attempt = 1; attempt <= maxCompensationAttempts; attempt++) {
            try {
                step.compensate(context);
                return true;
            } catch (RuntimeException e) {
                log.warn("Compensation attempt {}/{} failed for transfer {}: {}",
                        attempt, maxCompensationAttempts, context.transferId(), e.getMessage());
                recordAttemptSafely(context, TransferState.reasonOf(e));
                if (attempt == maxCompensationAttempts) {
                    return false;
                }
                sleepQuietly(delayMs);
                delayMs = Math.max(delayMs * 2, delayMs);
            }
        }
        return false;
    }

    private void recordAttemptSafely(SagaContext context, String reason) {
        if (context.transferId() == null) {
            return;
        }
        try {
            context.source().recordAttempt(context.transferId(), reason);
        } catch (RuntimeException ignored) {
            // Best-effort bookkeeping; do not mask the compensation retry flow.
        }
    }

    public TransferState resolveDuplicate(SagaContext context) {
        String key = context.request().idempotencyKey();
        Optional<TransferRecord> existing = context.source().findTransfer(key);
        for (int i = 0; i < DUPLICATE_POLL_ATTEMPTS && existing.isPresent()
                && existing.get().status() == TransferStatus.PENDING; i++) {
            sleepQuietly(DUPLICATE_POLL_INTERVAL_MS);
            existing = context.source().findTransfer(key);
        }

        if (existing.isEmpty()) {
            context.failureReason("Duplicate transfer key not found on source bank: " + key);
            return Failed.INSTANCE;
        }

        TransferRecord row = existing.get();
        context.transferId(row.id());
        return switch (row.status()) {
            case COMPLETED -> Completed.INSTANCE;
            case COMPENSATED -> {
                if (FRAUD_REASON.equals(row.failureReason())) {
                    context.markFraudRejected();
                } else {
                    context.failureReason(row.failureReason() != null ? row.failureReason() : "Compensated");
                }
                yield Compensated.INSTANCE;
            }
            case PENDING -> {
                context.failureReason(row.failureReason() != null
                        ? row.failureReason()
                        : "Duplicate transfer still pending");
                yield AwaitingRecovery.INSTANCE;
            }
            case FAILED -> {
                context.failureReason(row.failureReason() != null ? row.failureReason() : "Failed");
                yield Failed.INSTANCE;
            }
        };
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
