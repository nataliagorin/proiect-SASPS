package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

/**
 * Published by the replay for a stale PENDING transfer whose credit is missing; it gets one refund attempt, as in V1.
 */
public record ReplayCompensationRequested(TransferRequest request, long transferId) implements TransferEvent {

    public static final String RECOVERED_NO_CREDIT = "Recovered: no credit";

    public ReplayCompensationRequested {
        Objects.requireNonNull(request, "request must not be null");
    }
}
