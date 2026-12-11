package ro.saga.transfer.orchestration.steps;

import ro.saga.transfer.common.FraudCheckService;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.orchestration.FraudRejectedException;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.StepKind;
import ro.saga.transfer.orchestration.TransferStep;

/**
 * Asks the fraud service; the simulated service raises the FRAUD_TIMEOUT fault itself.
 */
public class FraudCheckStep implements TransferStep {

    private final FraudCheckService fraud;

    public FraudCheckStep(FraudCheckService fraud) {
        this.fraud = fraud;
    }

    @Override
    public StepKind kind() {
        return StepKind.NO_EFFECT;
    }

    @Override
    public void execute(SagaContext context) {
        if (fraud.check(context.request()) == FraudDecision.REJECTED) {
            throw new FraudRejectedException(context.request().idempotencyKey());
        }
    }
}
