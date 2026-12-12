package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.TransferOrchestrator;

/**
 * Failure occurred before the pivot. Compensates executed compensable steps in reverse order with retry.
 */
public final class Compensating implements TransferState {

    public static final Compensating INSTANCE = new Compensating();

    private Compensating() {
    }

    @Override
    public String name() {
        return "Compensating";
    }

    @Override
    public TransferState advance(SagaContext context, TransferOrchestrator orchestrator) {
        boolean compensated = orchestrator.compensateWithRetry(context);
        return compensated ? Compensated.INSTANCE : AwaitingRecovery.INSTANCE;
    }

    @Override
    public TransferState onFailure(SagaContext context, Throwable cause) {
        context.failureReason(TransferState.reasonOf(cause));
        return AwaitingRecovery.INSTANCE;
    }
}
