package ro.saga.transfer.orchestration.steps;

import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.StepKind;
import ro.saga.transfer.orchestration.TransferStep;

/**
 * Notifies the audit service; a failure here never undoes the transfer.
 */
public class AuditStep implements TransferStep {

    private final AuditService audit;

    public AuditStep(AuditService audit) {
        this.audit = audit;
    }

    @Override
    public StepKind kind() {
        return StepKind.RETRIABLE;
    }

    @Override
    public void execute(SagaContext context) {
        audit.record(context.transferId(), TransferOutcome.COMPLETED);
    }
}
