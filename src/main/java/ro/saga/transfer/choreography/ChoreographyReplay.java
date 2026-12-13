package ro.saga.transfer.choreography;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.TransferRequest;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Recovery of V3: restarts each stale PENDING transfer from its real state by publishing the event that continues
 * the saga, with the decisions of the V1 RecoveryJob: complete when the target holds the credit, otherwise refund.
 */
@Component
public class ChoreographyReplay {

    static final int MIN_STALENESS_TO_RESULT_TIMEOUT_RATIO = 2;

    private static final Logger log = LoggerFactory.getLogger(ChoreographyReplay.class);

    private final TransferEventBus bus;
    private final Banks banks;
    private final ChoreographedTransferService service;
    private final boolean enabled;
    private final Duration staleAfter;

    public ChoreographyReplay(
            TransferEventBus bus,
            Banks banks,
            ChoreographedTransferService service,
            @Value("${app.choreography.replay.enabled:false}") boolean enabled,
            @Value("${app.choreography.replay.stale-after-ms:5000}") long staleAfterMs) {
        long minimumStaleAfterMs = MIN_STALENESS_TO_RESULT_TIMEOUT_RATIO * service.resultTimeoutMs();
        if (staleAfterMs < minimumStaleAfterMs) {
            throw new IllegalArgumentException("app.choreography.replay.stale-after-ms must be at least "
                    + minimumStaleAfterMs + " ms (" + MIN_STALENESS_TO_RESULT_TIMEOUT_RATIO
                    + " x app.choreography.result-timeout-ms), so that events still queued after a result timeout"
                    + " are handled before the replay");
        }
        this.bus = bus;
        this.banks = banks;
        this.service = service;
        this.enabled = enabled;
        this.staleAfter = Duration.ofMillis(staleAfterMs);
    }

    @Scheduled(fixedDelayString = "${app.choreography.replay.interval-ms:1000}")
    public void run() {
        if (enabled) {
            runOnce();
        }
    }

    public int runOnce() {
        return replayOlderThan(staleAfter);
    }

    /**
     * Returns how many transfers got an event; their outcome follows asynchronously on the bus.
     */
    public int replayOlderThan(Duration age) {
        int replayed = 0;
        for (Bank sourceBank : Bank.values()) {
            for (TransferRecord row : stalePending(sourceBank, age)) {
                if (replay(sourceBank, row)) {
                    replayed++;
                }
            }
        }
        return replayed;
    }

    private List<TransferRecord> stalePending(Bank sourceBank, Duration age) {
        try {
            return banks.of(sourceBank).findPendingOlderThan(age);
        } catch (RuntimeException e) {
            log.error("Replay cannot query the stale pending transfers of {}: {}",
                    sourceBank.displayName(), e.getMessage());
            return List.of();
        }
    }

    private boolean replay(Bank sourceBank, TransferRecord row) {
        if (service.isAwaitingResult(row.idempotencyKey())) {
            log.debug("Replay skips transfer {}: its saga is still running", row.id());
            return false;
        }
        TransferRequest request = requestOf(sourceBank, row);
        Optional<TransferRecord> credit;
        try {
            credit = banks.of(request.toBank()).findTransfer(request.idempotencyKey());
        } catch (RuntimeException e) {
            log.warn("Replay cannot verify the target credit of transfer {}; it stays PENDING: {}",
                    row.id(), e.getMessage());
            return false;
        }
        TransferEvent next = credit.isPresent()
                ? new Credited(request, row.id())
                : new ReplayCompensationRequested(request, row.id());
        log.info("Replaying transfer {} with {}", row.id(), next.getClass().getSimpleName());
        bus.publish(next);
        return true;
    }

    private static TransferRequest requestOf(Bank sourceBank, TransferRecord row) {
        return new TransferRequest(row.idempotencyKey(), sourceBank, row.fromAccount(),
                otherBank(sourceBank), row.toAccount(), row.amount());
    }

    private static Bank otherBank(Bank bank) {
        return bank == Bank.ALPHA ? Bank.BETA : Bank.ALPHA;
    }
}
