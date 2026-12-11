package ro.saga.transfer.orchestration.steps;

import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.StepKind;
import ro.saga.transfer.orchestration.TransferStep;

import java.util.Optional;

/**
 * Credits the target account once; the pivot of the saga.
 */
public class CreditStep implements TransferStep {

    @Override
    public StepKind kind() {
        return StepKind.PIVOT;
    }

    @Override
    public void execute(SagaContext context) {
        context.target().creditOnce(context.request());
    }

    @Override
    public Optional<FaultPoint> faultAfter() {
        return Optional.of(FaultPoint.AFTER_CREDIT);
    }
}
