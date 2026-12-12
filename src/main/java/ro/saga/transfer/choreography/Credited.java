package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record Credited(TransferRequest request, long transferId) implements TransferEvent {

    public Credited {
        Objects.requireNonNull(request, "request must not be null");
    }
}
