package ro.saga.transfer.orchestration;

import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.common.TransferRequest;

/**
 * The data of one transfer, passed from step to step.
 */
public class SagaContext {

    private final TransferRequest request;
    private final BankOperations source;
    private final BankOperations target;
    private Long transferId;
    private String failureReason;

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
}
