package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record FraudRejected(TransferRequest request, long transferId, String reason) implements TransferEvent {

    public static final String REJECTED_BY_FRAUD_CHECK = "FRAUD_REJECTED";

    public FraudRejected {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
    }
}
