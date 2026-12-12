package ro.saga.transfer.choreography;

@FunctionalInterface
public interface TransferEventListener<E extends TransferEvent> {

    void on(E event);
}
