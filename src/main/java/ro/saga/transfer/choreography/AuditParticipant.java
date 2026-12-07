package ro.saga.transfer.choreography;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.TransferOutcome;

/**
 * Publishes Audited whether or not the audit succeeded: a completed transfer stays completed.
 */
@Component
public class AuditParticipant {

    private static final Logger log = LoggerFactory.getLogger(AuditParticipant.class);
    private static final int AUDIT_ATTEMPTS = 3;

    private final TransferEventBus bus;
    private final AuditService audit;

    public AuditParticipant(TransferEventBus bus, AuditService audit) {
        this.bus = bus;
        this.audit = audit;
    }

    @PostConstruct
    public void register() {
        bus.subscribe(Completed.class, event -> {
            recordWithRetry(event.transferId());
            bus.publish(new Audited(event.request(), event.transferId()));
        });
    }

    private void recordWithRetry(long transferId) {
        for (int attempt = 1; attempt <= AUDIT_ATTEMPTS; attempt++) {
            try {
                audit.record(transferId, TransferOutcome.COMPLETED);
                return;
            } catch (RuntimeException e) {
                log.warn("Audit attempt {} failed for transfer {}: {}", attempt, transferId, e.getMessage());
            }
        }
        log.error("Audit service unreachable after {} attempts for transfer {}; the transfer stays completed",
                AUDIT_ATTEMPTS, transferId);
    }
}
