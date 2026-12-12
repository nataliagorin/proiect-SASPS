package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record Compensated(TransferRequest request, long transferId, String reason) implements TransferEvent {

    public Compensated {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
    }
}
