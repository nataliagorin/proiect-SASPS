package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.orchestration.SagaContext;

/**
 * Terminal state for the synchronous call: transfer remains PENDING for OrchestratorRecovery.
 */
public final class AwaitingRecovery implements TransferState {

    public static final AwaitingRecovery INSTANCE = new AwaitingRecovery();

    private AwaitingRecovery() {
    }

    @Override
    public String name() {
        return "AwaitingRecovery";
    }

    @Override
    public boolean isTerminal() {
        return true;
    }

    @Override
    public TransferResult toResult(SagaContext context) {
        return TransferResult.awaitingRecovery(context.transferId(), context.failureReason());
    }
}
