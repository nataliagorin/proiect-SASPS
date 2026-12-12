package ro.saga.transfer.orchestration.steps;

import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.StepKind;
import ro.saga.transfer.orchestration.TransferStep;

import java.util.Optional;

/**
 * Debits the source account and records the transfer as PENDING.
 * Triggers {@link FaultPoint#DURING_COMPENSATION} inside {@link #compensate(SagaContext)}.
 */
public class DebitStep implements TransferStep {

    private final FaultInjector faults;

    public DebitStep() {
        this(FaultInjector.NONE);
    }

    public DebitStep(FaultInjector faults) {
        this.faults = faults;
    }

    @Override
    public StepKind kind() {
        return StepKind.COMPENSABLE;
    }

    @Override
    public void execute(SagaContext context) {
        context.transferId(context.source().debitAndRecordPending(context.request()));
    }

    @Override
    public void compensate(SagaContext context) {
        faults.maybeFail(FaultPoint.DURING_COMPENSATION);
        context.source().compensate(context.transferId(), context.failureReason());
    }

    @Override
    public Optional<FaultPoint> faultAfter() {
        return Optional.of(FaultPoint.AFTER_DEBIT);
    }
}
