package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record Audited(TransferRequest request, long transferId) implements TransferEvent {

    public Audited {
        Objects.requireNonNull(request, "request must not be null");
    }
}
