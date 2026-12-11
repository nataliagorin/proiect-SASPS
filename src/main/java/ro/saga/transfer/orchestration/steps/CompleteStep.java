package ro.saga.transfer.orchestration.steps;

import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.StepKind;
import ro.saga.transfer.orchestration.TransferStep;

/**
 * Marks the source row COMPLETED.
 */
public class CompleteStep implements TransferStep {

    @Override
    public StepKind kind() {
        return StepKind.RETRIABLE;
    }

    @Override
    public void execute(SagaContext context) {
        context.source().markCompleted(context.transferId());
    }
}
