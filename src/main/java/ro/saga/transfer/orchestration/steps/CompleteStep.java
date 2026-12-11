package ro.saga.transfer.orchestration.steps;

import ro.saga.transfer.common.TransferStatus;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.StepKind;
import ro.saga.transfer.orchestration.TransferStep;

/**
 * Marks the source row COMPLETED; a row that is already COMPLETED counts as done.
 */
public class CompleteStep implements TransferStep {

    @Override
    public StepKind kind() {
        return StepKind.RETRIABLE;
    }

    @Override
    public void execute(SagaContext context) {
        if (context.source().markCompleted(context.transferId())) {
            return;
        }
        boolean alreadyCompleted = context.source().findTransfer(context.transferId())
                .map(row -> row.status() == TransferStatus.COMPLETED)
                .orElse(false);
        if (!alreadyCompleted) {
            throw new IllegalStateException("Transfer " + context.transferId() + " could not be marked completed");
        }
    }
}
