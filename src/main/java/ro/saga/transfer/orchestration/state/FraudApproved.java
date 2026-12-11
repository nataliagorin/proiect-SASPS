package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.TransferOrchestrator;
import ro.saga.transfer.orchestration.TransferStep;

/**
 * Fraud check passed. Executes the pivot step (idempotent credit on target bank).
 */
public final class FraudApproved implements TransferState {

    public static final FraudApproved INSTANCE = new FraudApproved();

    private FraudApproved() {
    }

    @Override
    public String name() {
        return "FraudApproved";
    }

    @Override
    public TransferState advance(SagaContext context, TransferOrchestrator orchestrator) {
        TransferStep credit = orchestrator.creditStep();
        try {
            credit.execute(context);
            credit.faultAfter().ifPresent(orchestrator.faults()::maybeFail);
            return Credited.INSTANCE;
        } catch (RuntimeException e) {
            return onFailure(context, e);
        }
    }

    @Override
    public TransferState onFailure(SagaContext context, Throwable cause) {
        // Pivot rule: before compensating, verify whether the credit actually landed on the target bank.
        try {
            if (context.target().findTransfer(context.request().idempotencyKey()).isPresent()) {
                return Credited.INSTANCE;
            }
        } catch (RuntimeException probeFailure) {
            // Target bank unreachable; never compensate blindly or we risk creating money.
            context.failureReason(TransferState.reasonOf(cause));
            return AwaitingRecovery.INSTANCE;
        }
        context.failureReason(TransferState.reasonOf(cause));
        return Compensating.INSTANCE;
    }
}
