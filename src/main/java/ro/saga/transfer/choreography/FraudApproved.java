package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record FraudApproved(TransferRequest request, long transferId) implements TransferEvent {

    public FraudApproved {
        Objects.requireNonNull(request, "request must not be null");
    }
}
