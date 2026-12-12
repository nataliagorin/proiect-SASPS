package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.orchestration.SagaContext;

/**
 * Terminal state: debit was refunded on the source bank.
 */
public final class Compensated implements TransferState {

    public static final Compensated INSTANCE = new Compensated();

    private Compensated() {
    }

    @Override
    public String name() {
        return "Compensated";
    }

    @Override
    public boolean isTerminal() {
        return true;
    }

    @Override
    public TransferResult toResult(SagaContext context) {
        if (context.isFraudRejected()) {
            return TransferResult.rejectedFraud(context.transferId());
        }
        return TransferResult.compensated(context.transferId(), context.failureReason());
    }
}
