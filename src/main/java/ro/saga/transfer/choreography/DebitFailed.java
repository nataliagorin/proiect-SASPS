package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;
import java.util.Set;

public record DebitFailed(TransferRequest request, TransferOutcome outcome, String reason) implements TransferEvent {

    private static final Set<TransferOutcome> OUTCOMES_BEFORE_DEBIT =
            Set.of(TransferOutcome.REJECTED_INSUFFICIENT_FUNDS, TransferOutcome.FAILED_TECHNICAL);

    public DebitFailed {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        if (!OUTCOMES_BEFORE_DEBIT.contains(outcome)) {
            throw new IllegalArgumentException("A failed debit can only end as " + OUTCOMES_BEFORE_DEBIT);
        }
    }
}
