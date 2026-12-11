package ro.saga.transfer.orchestration;

/**
 * Raised by the fraud step when the transfer is refused; a business outcome, not a technical failure.
 */
public class FraudRejectedException extends RuntimeException {

    public FraudRejectedException(String idempotencyKey) {
        super("Transfer " + idempotencyKey + " rejected by the fraud check");
    }
}
