package ro.saga.transfer.orchestration.steps;

import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.StepKind;
import ro.saga.transfer.orchestration.TransferStep;

import java.util.Optional;

/**
 * Debits the source account and records the transfer as PENDING.
 */
public class DebitStep implements TransferStep {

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
        context.source().compensate(context.transferId(), context.failureReason());
    }

    @Override
    public Optional<FaultPoint> faultAfter() {
        return Optional.of(FaultPoint.AFTER_DEBIT);
    }
}
