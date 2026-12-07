package ro.saga.transfer.choreography;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.TransferOutcome;

import java.util.stream.IntStream;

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
        bus.subscribe(Completed.class, this::audit);
    }

    private void audit(Completed event) {
        if (!recorded(event.transferId())) {
            log.error("Transfer {}: no audit after {} tries; it stays COMPLETED", event.transferId(), AUDIT_ATTEMPTS);
        }
        bus.publish(new Audited(event.request(), event.transferId()));
    }

    // anyMatch stops at the first try the audit service accepts.
    private boolean recorded(long transferId) {
        return IntStream.rangeClosed(1, AUDIT_ATTEMPTS).anyMatch(attempt -> tryRecord(transferId, attempt));
    }

    private boolean tryRecord(long transferId, int attempt) {
        try {
            audit.record(transferId, TransferOutcome.COMPLETED);
            return true;
        } catch (RuntimeException e) {
            log.warn("Transfer {}: audit try {}/{} failed: {}",
                    transferId, attempt, AUDIT_ATTEMPTS, FailureReasons.of(e));
            return false;
        }
    }
}
