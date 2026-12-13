package ro.saga.transfer.choreography;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.InvariantReport;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V3 under load with the production timings (result timeout 2500 ms, replay threshold 5000 ms).
 */
@TestPropertySource(properties = "app.recovery.enabled=false")
class V3EnduranceTest extends AbstractBankIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(V3EnduranceTest.class);

    private static final int CALLER_THREADS = 16;
    private static final int TRANSFERS_PER_THREAD = 1000;
    private static final double FAULT_RATE = 0.1;
    private static final long SEED = 42;
    private static final long LOAD_TIMEOUT_SECONDS = 600;
    private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);
    private static final long REPLAY_INTERVAL_MS = 500;
    private static final String AWAITING_RECOVERY = "awaitingRecovery";

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    private TransferEventBus bus;

    @BeforeEach
    void setUp() {
        ledger.resetData();
        bus = SimulatedChoreography.newBus();
    }

    @AfterEach
    void closeBus() {
        bus.close();
    }

    @Test
    void sixteenThreadsWithTenPercentFaultsEverywhere_endConsistentAfterReplay() throws Exception {
        ChoreographedTransferService service = SimulatedChoreography.start(bus, banks, SEED, FAULT_RATE);
        ChoreographyReplay replay =
                new ChoreographyReplay(bus, banks, service, false, SimulatedChoreography.STALE_AFTER_MS);

        List<TransferResult> results = runLoad(service,
                SimulatedChoreography.workload(SEED, CALLER_THREADS, TRANSFERS_PER_THREAD, "v3-endurance"));
        assertThat(service.pendingResultCount()).isZero();
        int replayRounds = replayUntilNoPendingLeft(replay);

        Map<String, Long> distribution = distributionOf(results);
        InvariantReport report = invariants.check();
        log.info("V3 endurance: {} transfers, distribution {}, replay rounds {}, {}",
                results.size(), distribution, replayRounds, report);

        assertThat(results).hasSize(CALLER_THREADS * TRANSFERS_PER_THREAD);
        assertThat(report.moneyLost()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(report.negativeBalances()).isZero();
        assertThat(report.pendingTransfers()).isZero();
        assertThat(report.isConsistent()).isTrue();
        assertThat(distribution.getOrDefault("COMPLETED", 0L)).isPositive();
    }

    private static List<TransferResult> runLoad(
            ChoreographedTransferService service, List<List<TransferRequest>> perThread) throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<List<TransferResult>>> callers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(CALLER_THREADS)) {
            for (List<TransferRequest> requests : perThread) {
                callers.add(pool.submit(() -> {
                    startGate.await();
                    return requests.stream().map(service::transfer).toList();
                }));
            }
            startGate.countDown();
            List<TransferResult> results = new ArrayList<>();
            for (Future<List<TransferResult>> caller : callers) {
                results.addAll(caller.get(LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    // A replayed event is handled asynchronously, so the rows are checked again on the next round.
    private int replayUntilNoPendingLeft(ChoreographyReplay replay) throws InterruptedException {
        long deadline = System.nanoTime() + RECOVERY_TIMEOUT.toNanos();
        int rounds = 0;
        while (invariants.check().pendingTransfers() > 0 && System.nanoTime() < deadline) {
            replay.runOnce();
            rounds++;
            Thread.sleep(REPLAY_INTERVAL_MS);
        }
        return rounds;
    }

    private static Map<String, Long> distributionOf(List<TransferResult> results) {
        return results.stream().collect(Collectors.groupingBy(
                V3EnduranceTest::categoryOf, TreeMap::new, Collectors.counting()));
    }

    private static String categoryOf(TransferResult result) {
        return result.status() == TransferStatus.PENDING ? AWAITING_RECOVERY : result.outcome().name();
    }
}
