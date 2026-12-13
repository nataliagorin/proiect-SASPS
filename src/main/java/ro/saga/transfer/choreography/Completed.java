package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record Completed(TransferRequest request, long transferId) implements TransferEvent {

    public Completed {
        Objects.requireNonNull(request, "request must not be null");
    }
}
