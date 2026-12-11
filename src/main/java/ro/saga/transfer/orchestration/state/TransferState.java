package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.TransferOrchestrator;

/**
 * State pattern: each state decides the next step to execute and the transition on failure.
 * Implementations are stateless singletons to avoid per-step allocation overhead.
 */
public interface TransferState {

    String name();

    default boolean isTerminal() {
        return false;
    }

    default TransferState advance(SagaContext context, TransferOrchestrator orchestrator) {
        throw new IllegalStateException("Cannot advance from terminal state " + name());
    }

    default TransferState onFailure(SagaContext context, Throwable cause) {
        throw new IllegalStateException("Unexpected failure in state " + name(), cause);
    }

    default TransferResult toResult(SagaContext context) {
        throw new IllegalStateException("State " + name() + " is not terminal");
    }

    static String reasonOf(Throwable cause) {
        if (cause == null) {
            return "Unknown failure";
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }
}
