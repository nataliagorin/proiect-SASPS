package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.orchestration.SagaContext;

/**
 * Terminal state: transfer failed before debiting the source account (no side effects).
 */
public final class Failed implements TransferState {

    public static final Failed INSTANCE = new Failed();

    private Failed() {
    }

    @Override
    public String name() {
        return "Failed";
    }

    @Override
    public boolean isTerminal() {
        return true;
    }

    @Override
    public TransferResult toResult(SagaContext context) {
        if (context.isInsufficientFunds()) {
            return TransferResult.rejectedInsufficientFunds();
        }
        return TransferResult.failedBeforeDebit(context.failureReason());
    }
}
