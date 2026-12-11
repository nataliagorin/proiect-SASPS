package ro.saga.transfer.orchestration.state;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.TransferOrchestrator;

/**
 * Pivot succeeded: money is credited on target bank. Marks the source row COMPLETED and runs audit.
 * Never compensates from this state.
 */
public final class Credited implements TransferState {

    private static final Logger log = LoggerFactory.getLogger(Credited.class);

    public static final Credited INSTANCE = new Credited();

    private Credited() {
    }

    @Override
    public String name() {
        return "Credited";
    }

    @Override
    public TransferState advance(SagaContext context, TransferOrchestrator orchestrator) {
        try {
            orchestrator.completeStep().execute(context);
        } catch (RuntimeException e) {
            return onFailure(context, e);
        }

        try {
            orchestrator.auditStep().execute(context);
        } catch (RuntimeException e) {
            log.warn("Audit failed for completed transfer {}: {}", context.transferId(), e.getMessage());
        }
        return Completed.INSTANCE;
    }

    @Override
    public TransferState onFailure(SagaContext context, Throwable cause) {
        context.failureReason(TransferState.reasonOf(cause));
        return AwaitingRecovery.INSTANCE;
    }
}
