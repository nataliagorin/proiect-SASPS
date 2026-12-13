package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record TransferRequested(TransferRequest request) implements TransferEvent {

    public TransferRequested {
        Objects.requireNonNull(request, "request must not be null");
    }
}
