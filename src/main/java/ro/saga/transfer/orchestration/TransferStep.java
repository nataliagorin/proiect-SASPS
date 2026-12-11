package ro.saga.transfer.orchestration;

import ro.saga.transfer.common.FaultPoint;

import java.util.Optional;

/**
 * Command: one step of the transfer saga, with the operation that undoes it.
 */
public interface TransferStep {

    StepKind kind();

    void execute(SagaContext context);

    /** Undoes {@link #execute(SagaContext)}; only called for {@link StepKind#COMPENSABLE} steps. */
    default void compensate(SagaContext context) {
    }

    /** The fault point the orchestrator triggers right after this step succeeded. */
    default Optional<FaultPoint> faultAfter() {
        return Optional.empty();
    }
}
