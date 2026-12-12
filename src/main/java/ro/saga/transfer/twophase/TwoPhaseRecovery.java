package ro.saga.transfer.twophase;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.saga.transfer.bank.PreparedTransactions;
import ro.saga.transfer.common.Bank;

import java.time.Duration;

/**
 * Finishes V4 transfers whose coordinator stopped between PREPARE and COMMIT PREPARED (crash, error, timeout).
 * Presumed abort: without a logged COMMIT, recovery logs ABORT and rolls back.
 */
@Component
public class TwoPhaseRecovery {

    private static final Logger log = LoggerFactory.getLogger(TwoPhaseRecovery.class);

    private final PreparedTransactions prepared;
    private final DecisionLog decisions;
    private final boolean enabled;
    private final Duration staleAfter;

    public TwoPhaseRecovery(
            PreparedTransactions prepared,
            DecisionLog decisions,
            @Value("${app.twophase.recovery.enabled:false}") boolean enabled,
            @Value("${app.twophase.recovery.stale-after-ms:5000}") long staleAfterMs) {
        this.prepared = prepared;
        this.decisions = decisions;
        this.enabled = enabled;
        this.staleAfter = Duration.ofMillis(staleAfterMs);
    }

    @Scheduled(fixedDelayString = "${app.twophase.recovery.interval-ms:1000}")
    public void run() {
        if (enabled) {
            recover(staleAfter);
        }
    }

    /** Resolves every V4 transaction prepared more than {@code age} ago. Returns how many were resolved. */
    public int recover(Duration age) {
        int resolved = 0;
        for (Bank bank : Bank.values()) {
            for (String gid : prepared.listPreparedOlderThan(bank, TransactionIds.PREFIX, age)) {
                try {
                    String key = TransactionIds.keyOf(gid);
                    if (decisions.decide(key, DecisionLog.Decision.ABORT) == DecisionLog.Decision.COMMIT) {
                        prepared.commitPrepared(bank, gid);
                        log.info("TwoPhaseRecovery: committed {} in {}", gid, bank.displayName());
                    } else {
                        prepared.rollbackPrepared(bank, gid);
                        log.info("TwoPhaseRecovery: rolled back {} in {}", gid, bank.displayName());
                    }
                    resolved++;
                } catch (RuntimeException e) {
                    log.error("TwoPhaseRecovery: could not resolve {} in {}: {}", gid, bank.displayName(),
                            e.getMessage());
                }
            }
        }
        return resolved;
    }
}
