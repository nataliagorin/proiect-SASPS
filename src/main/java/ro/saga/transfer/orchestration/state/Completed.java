package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.orchestration.SagaContext;

/**
 * Terminal state: transfer succeeded and source row is marked COMPLETED.
 */
public final class Completed implements TransferState {

    public static final Completed INSTANCE = new Completed();

    private Completed() {
    }

    @Override
    public String name() {
        return "Completed";
    }

    @Override
    public boolean isTerminal() {
        return true;
    }

    @Override
    public TransferResult toResult(SagaContext context) {
        return TransferResult.completed(context.transferId());
    }
}
