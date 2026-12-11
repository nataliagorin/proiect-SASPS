package ro.saga.transfer.orchestration;

import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.common.TransferRequest;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Mutable per-transfer data passed between steps and states during one saga execution.
 */
public class SagaContext {

    private final TransferRequest request;
    private final BankOperations source;
    private final BankOperations target;
    private final Deque<TransferStep> executedCompensableSteps = new ArrayDeque<>();

    private Long transferId;
    private String failureReason;
    private boolean fraudRejected;
    private boolean insufficientFunds;

    public SagaContext(TransferRequest request, BankOperations source, BankOperations target) {
        this.request = request;
        this.source = source;
        this.target = target;
    }

    public TransferRequest request() {
        return request;
    }

    public BankOperations source() {
        return source;
    }

    public BankOperations target() {
        return target;
    }

    public Long transferId() {
        return transferId;
    }

    public void transferId(long transferId) {
        this.transferId = transferId;
    }

    public String failureReason() {
        return failureReason;
    }

    public void failureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    public boolean isFraudRejected() {
        return fraudRejected;
    }

    public void markFraudRejected() {
        this.fraudRejected = true;
    }

    public boolean isInsufficientFunds() {
        return insufficientFunds;
    }

    public void markInsufficientFunds() {
        this.insufficientFunds = true;
    }

    public void recordExecuted(TransferStep step) {
        if (step.kind() == StepKind.COMPENSABLE) {
            executedCompensableSteps.push(step);
        }
    }

    public Deque<TransferStep> executedCompensableSteps() {
        return executedCompensableSteps;
    }
}
