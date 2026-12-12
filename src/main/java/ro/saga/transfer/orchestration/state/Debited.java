package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.orchestration.FraudRejectedException;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.TransferOrchestrator;

/**
 * Source account has been debited (PENDING). Runs the fraud check next.
 */
public final class Debited implements TransferState {

    public static final Debited INSTANCE = new Debited();

    static final String FRAUD_REJECTION_REASON = "Rejected by the fraud check";

    private Debited() {
    }

    @Override
    public String name() {
        return "Debited";
    }

    @Override
    public TransferState advance(SagaContext context, TransferOrchestrator orchestrator) {
        try {
            orchestrator.fraudCheckStep().execute(context);
            return FraudApproved.INSTANCE;
        } catch (RuntimeException e) {
            return onFailure(context, e);
        }
    }

    @Override
    public TransferState onFailure(SagaContext context, Throwable cause) {
        if (cause instanceof FraudRejectedException) {
            context.markFraudRejected();
            context.failureReason(FRAUD_REJECTION_REASON);
        } else {
            context.failureReason(TransferState.reasonOf(cause));
        }
        return Compensating.INSTANCE;
    }
}
