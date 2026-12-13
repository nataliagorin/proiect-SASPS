package ro.saga.transfer.choreography;

import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.FraudCheckService;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.common.TransferRequest;

@Component
public class FraudParticipant {

    private final TransferEventBus bus;
    private final FaultInjector faults;
    private final FraudCheckService fraud;

    public FraudParticipant(TransferEventBus bus, FaultInjector faults, FraudCheckService fraud) {
        this.bus = bus;
        this.faults = faults;
        this.fraud = fraud;
    }

    @PostConstruct
    public void register() {
        bus.subscribe(Debited.class, event -> bus.publish(check(event.request(), event.transferId())));
    }

    // AFTER_DEBIT fails on receiving Debited, so the compensation can never overtake a credit of the same transfer.
    private TransferEvent check(TransferRequest request, long transferId) {
        try {
            faults.maybeFail(FaultPoint.AFTER_DEBIT);
            return fraud.check(request) == FraudDecision.APPROVED
                    ? new FraudApproved(request, transferId)
                    : new FraudRejected(request, transferId, FraudRejected.REJECTED_BY_FRAUD_CHECK);
        } catch (RuntimeException e) {
            return new FraudRejected(request, transferId, FailureReasons.of(e));
        }
    }
}
