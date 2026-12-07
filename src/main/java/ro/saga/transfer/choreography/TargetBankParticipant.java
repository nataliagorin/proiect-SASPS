package ro.saga.transfer.choreography;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.common.TransferRequest;

@Component
public class TargetBankParticipant {

    private static final Logger log = LoggerFactory.getLogger(TargetBankParticipant.class);

    private final TransferEventBus bus;
    private final Banks banks;

    public TargetBankParticipant(TransferEventBus bus, Banks banks) {
        this.bus = bus;
        this.banks = banks;
    }

    @PostConstruct
    public void register() {
        bus.subscribe(FraudApproved.class, event -> bus.publish(credit(event.request(), event.transferId())));
    }

    private TransferEvent credit(TransferRequest request, long transferId) {
        BankOperations target = banks.of(request.toBank());
        try {
            target.creditOnce(request);
            return new Credited(request, transferId);
        } catch (RuntimeException e) {
            return verifyCredit(target, request, transferId, e);
        }
    }

    // The credit may have committed before the error reached us, so only a missing row allows a refund.
    private static TransferEvent verifyCredit(
            BankOperations target, TransferRequest request, long transferId, RuntimeException creditError) {
        try {
            return target.findTransfer(request.idempotencyKey()).isPresent()
                    ? new Credited(request, transferId)
                    : new CreditFailed(request, transferId, FailureReasons.of(creditError));
        } catch (RuntimeException e) {
            log.warn("Cannot verify the target credit of transfer {}: {}", transferId, e.getMessage());
            return new RecoveryNeeded(request, transferId, "Target state uncertain: " + FailureReasons.of(creditError));
        }
    }
}
