package ro.saga.transfer.choreography;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.DuplicateTransferException;
import ro.saga.transfer.bank.InsufficientFundsException;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferStatus;

import java.util.Optional;

/**
 * Owns the source bank side of a transfer: the debit, the final COMPLETED mark and the compensating refund.
 */
@Component
public class SourceBankParticipant {

    private static final Logger log = LoggerFactory.getLogger(SourceBankParticipant.class);
    private static final int MARK_COMPLETED_ATTEMPTS = 3;

    private final TransferEventBus bus;
    private final Banks banks;
    private final FaultInjector faults;
    private final int maxCompensationAttempts;
    private final long compensationBackoffMs;

    public SourceBankParticipant(
            TransferEventBus bus,
            Banks banks,
            FaultInjector faults,
            @Value("${app.compensation.max-attempts:3}") int maxCompensationAttempts,
            @Value("${app.compensation.backoff-ms:50}") long compensationBackoffMs) {
        this.bus = bus;
        this.banks = banks;
        this.faults = faults;
        this.maxCompensationAttempts = maxCompensationAttempts;
        this.compensationBackoffMs = compensationBackoffMs;
    }

    @PostConstruct
    public void register() {
        bus.subscribe(TransferRequested.class, event -> bus.publish(debit(event.request())));
        bus.subscribe(Credited.class, event -> bus.publish(complete(event.request(), event.transferId())));
        bus.subscribe(FraudRejected.class,
                event -> bus.publish(compensate(event.request(), event.transferId(), event.reason())));
        bus.subscribe(CreditFailed.class,
                event -> bus.publish(compensate(event.request(), event.transferId(), event.reason())));
        bus.subscribe(ReplayCompensationRequested.class,
                event -> replayCompensation(event.request(), event.transferId()));
    }

    private TransferEvent debit(TransferRequest request) {
        try {
            return new Debited(request, source(request).debitAndRecordPending(request));
        } catch (InsufficientFundsException e) {
            return new DebitFailed(request, TransferOutcome.REJECTED_INSUFFICIENT_FUNDS, FailureReasons.of(e));
        } catch (DuplicateTransferException e) {
            return existingTransfer(request);
        } catch (RuntimeException e) {
            return new DebitFailed(request, TransferOutcome.FAILED_TECHNICAL, FailureReasons.of(e));
        }
    }

    private TransferEvent existingTransfer(TransferRequest request) {
        try {
            return source(request).findTransfer(request.idempotencyKey())
                    .<TransferEvent>map(record -> new AlreadyProcessed(request, record))
                    .orElseGet(() -> new DebitFailed(request, TransferOutcome.FAILED_TECHNICAL,
                            "Duplicate transfer detected but record not found"));
        } catch (RuntimeException e) {
            return new DebitFailed(request, TransferOutcome.FAILED_TECHNICAL, FailureReasons.of(e));
        }
    }

    private TransferEvent complete(TransferRequest request, long transferId) {
        boolean faultAfterCredit = false;
        try {
            faults.maybeFail(FaultPoint.AFTER_CREDIT);
        } catch (RuntimeException e) {
            log.warn("Transfer {}: injected AFTER_CREDIT fault on Credited, completing anyway: {}",
                    transferId, FailureReasons.of(e));
            faultAfterCredit = true;
        }
        return markCompleted(request, transferId, faultAfterCredit ? "Fault after credit" : "Could not mark completed");
    }

    private TransferEvent markCompleted(TransferRequest request, long transferId, String reasonIfExhausted) {
        BankOperations source = source(request);
        for (int attempt = 1; attempt <= MARK_COMPLETED_ATTEMPTS; attempt++) {
            try {
                if (source.markCompleted(transferId) || isCompleted(source, transferId)) {
                    return new Completed(request, transferId);
                }
            } catch (RuntimeException e) {
                log.warn("Transfer {}: COMPLETED mark try {}/{} failed: {}",
                        transferId, attempt, MARK_COMPLETED_ATTEMPTS, FailureReasons.of(e));
            }
        }
        return new RecoveryNeeded(request, transferId, reasonIfExhausted);
    }

    private static boolean isCompleted(BankOperations source, long transferId) {
        return source.findTransfer(transferId)
                .map(record -> record.status() == TransferStatus.COMPLETED)
                .orElse(false);
    }

    private TransferEvent compensate(TransferRequest request, long transferId, String reason) {
        return compensateUnlessCredited(request, transferId, reason, this::refundWithRetry);
    }

    // Nobody waits for a replay, so an unresolved one is only logged: the row stays PENDING for the next run.
    private void replayCompensation(TransferRequest request, long transferId) {
        TransferEvent outcome = compensateUnlessCredited(
                request, transferId, ReplayCompensationRequested.RECOVERED_NO_CREDIT, this::refundOnce);
        if (outcome instanceof RecoveryNeeded unresolved) {
            log.warn("Replay left transfer {} PENDING for the next run: {}", transferId, unresolved.reason());
        } else {
            bus.publish(outcome);
        }
    }

    private TransferEvent compensateUnlessCredited(
            TransferRequest request, long transferId, String reason, Refund refund) {
        Optional<TransferRecord> credit;
        try {
            credit = banks.of(request.toBank()).findTransfer(request.idempotencyKey());
        } catch (RuntimeException e) {
            log.warn("Cannot verify the target credit of transfer {}: {}", transferId, e.getMessage());
            return new RecoveryNeeded(request, transferId, "Target state uncertain: " + FailureReasons.of(e));
        }
        if (credit.isPresent()) {
            // Refunding here would create money: the target already holds the credit.
            log.info("Transfer {} is already credited; completing it instead of compensating", transferId);
            return markCompleted(request, transferId, "Could not mark completed");
        }
        return refund.attempt(request, transferId, reason);
    }

    private TransferEvent refundWithRetry(TransferRequest request, long transferId, String reason) {
        BankOperations source = source(request);
        long backoff = compensationBackoffMs;
        for (int attempt = 1; attempt <= maxCompensationAttempts; attempt++) {
            try {
                faults.maybeFail(FaultPoint.DURING_COMPENSATION);
                return refund(request, transferId, reason);
            } catch (RuntimeException e) {
                log.warn("Transfer {}: refund try {}/{} failed: {}",
                        transferId, attempt, maxCompensationAttempts, FailureReasons.of(e));
                recordAttempt(source, transferId, reason + ": " + FailureReasons.of(e));
            }
            if (attempt < maxCompensationAttempts && !pause(backoff)) {
                break;
            }
            backoff *= 2;
        }
        log.error("Transfer {}: refund gave up after {} tries; publishing RecoveryNeeded",
                transferId, maxCompensationAttempts);
        return new RecoveryNeeded(request, transferId, reason);
    }

    // One attempt without injected faults, backoff or attempt count, exactly like the V1 RecoveryJob.
    private TransferEvent refundOnce(TransferRequest request, long transferId, String reason) {
        try {
            return refund(request, transferId, reason);
        } catch (RuntimeException e) {
            return new RecoveryNeeded(request, transferId, reason + ": " + FailureReasons.of(e));
        }
    }

    private TransferEvent refund(TransferRequest request, long transferId, String reason) {
        return source(request).compensate(transferId, reason)
                ? new Compensated(request, transferId, reason)
                : currentState(request, transferId);
    }

    private TransferEvent currentState(TransferRequest request, long transferId) {
        return source(request).findTransfer(transferId)
                .<TransferEvent>map(record -> new AlreadyProcessed(request, record))
                .orElseGet(() -> new RecoveryNeeded(request, transferId, "Transfer record not found"));
    }

    private static void recordAttempt(BankOperations source, long transferId, String reason) {
        try {
            source.recordAttempt(transferId, reason);
        } catch (RuntimeException e) {
            log.warn("Transfer {}: the failed refund try could not be recorded: {}", transferId, FailureReasons.of(e));
        }
    }

    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private BankOperations source(TransferRequest request) {
        return banks.of(request.fromBank());
    }

    @FunctionalInterface
    private interface Refund {

        TransferEvent attempt(TransferRequest request, long transferId, String reason);
    }
}
