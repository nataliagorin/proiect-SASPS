package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record Debited(TransferRequest request, long transferId) implements TransferEvent {

    public Debited {
        Objects.requireNonNull(request, "request must not be null");
    }
}
