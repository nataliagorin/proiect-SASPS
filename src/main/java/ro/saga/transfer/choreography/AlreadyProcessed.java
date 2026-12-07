package ro.saga.transfer.choreography;

import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.TransferRequest;

import java.util.Objects;

public record AlreadyProcessed(TransferRequest request, TransferRecord record) implements TransferEvent {

    public AlreadyProcessed {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(record, "record must not be null");
    }
}
