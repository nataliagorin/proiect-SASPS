package ro.saga.transfer.orchestration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.InvariantReport;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.fault.FaultProperties;
import ro.saga.transfer.fault.SimulatedFaultInjector;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "app.recovery.enabled=false")
class V2EnduranceTest extends AbstractBankIntegrationTest {

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    @Autowired
    private OrchestratorRecovery recovery;

    private BankOperations alpha;
    private BankOperations beta;

    @BeforeEach
    void resetData() {
        ledger.resetData();
        alpha = banks.of(Bank.ALPHA);
        beta = banks.of(Bank.BETA);
    }

    @Test
    void concurrentDuplicateKey_16Threads_movesMoneyExactlyOnce() throws Exception {
        OrchestratedTransferService service = new OrchestratedTransferService(
                banks, FaultInjector.NONE, req -> FraudDecision.APPROVED, (id, outcome) -> {}, 3, 10L);
        TransferRequest req = new TransferRequest(
                "v2-concurrent-dup", Bank.ALPHA, 1, Bank.BETA, 2, new BigDecimal("100.00"));

        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<TransferResult>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return service.transfer(req);
                }));
            }
            ready.await();
            go.countDown();

            List<TransferResult> results = new ArrayList<>();
            for (Future<TransferResult> future : futures) {
                results.add(future.get());
            }

            assertThat(results).hasSize(threads);
            assertThat(results).allSatisfy(r -> {
                assertThat(r.isSuccess()).isTrue();
                assertThat(r.outcome()).isEqualTo(TransferOutcome.COMPLETED);
                assertThat(r.transferId()).isEqualTo(results.getFirst().transferId());
            });
        }

        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void endurance_1000Transfers_16Threads_10PercentFaults_preservesAllInvariants() throws Exception {
        SimulatedFaultInjector faults = new SimulatedFaultInjector(
                new FaultProperties(12345L, 0.10, EnumSet.allOf(FaultPoint.class)));
        OrchestratedTransferService service = new OrchestratedTransferService(
                banks, faults, req -> FraudDecision.APPROVED, (id, outcome) -> {}, 3, 5L);

        int threads = 16;
        int totalTransfers = 1000;
        Random rng = new Random(99L);
        List<TransferRequest> requests = new ArrayList<>(totalTransfers);
        for (int i = 0; i < totalTransfers; i++) {
            boolean alphaToBeta = rng.nextBoolean();
            Bank from = alphaToBeta ? Bank.ALPHA : Bank.BETA;
            Bank to = alphaToBeta ? Bank.BETA : Bank.ALPHA;
            long fromAccount = 1 + rng.nextInt(100);
            long toAccount = 1 + rng.nextInt(100);
            BigDecimal amount = BigDecimal.valueOf(1 + rng.nextInt(25));
            requests.add(new TransferRequest("v2-endurance-" + i, from, fromAccount, to, toAccount, amount));
        }

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<TransferResult>> futures = new ArrayList<>(totalTransfers);
            for (TransferRequest req : requests) {
                futures.add(pool.submit(() -> service.transfer(req)));
            }
            for (Future<TransferResult> future : futures) {
                TransferResult result = future.get();
                assertThat(result).isNotNull();
                assertThat(result.outcome()).isNotNull();
            }
        }

        // Quiescence: reconcile any transfers whose inline compensation exhausted retries.
        recovery.recover(Duration.ZERO);

        InvariantReport report = invariants.check();
        assertThat(report.isConsistent())
                .withFailMessage("Invariants violated: %s", report)
                .isTrue();
    }

    @Test
    void sameSeed_twoRuns_produceIdenticalOutcomesAndBalances() {
        List<TransferOutcome> firstRun = runSeededBatch(42L);
        BigDecimal firstAlpha1 = alpha.balanceOf(1);
        BigDecimal firstBeta2 = beta.balanceOf(2);

        ledger.resetData();

        List<TransferOutcome> secondRun = runSeededBatch(42L);
        BigDecimal secondAlpha1 = alpha.balanceOf(1);
        BigDecimal secondBeta2 = beta.balanceOf(2);

        assertThat(secondRun).isEqualTo(firstRun);
        assertThat(secondAlpha1).isEqualByComparingTo(firstAlpha1);
        assertThat(secondBeta2).isEqualByComparingTo(firstBeta2);
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    private List<TransferOutcome> runSeededBatch(long seed) {
        SimulatedFaultInjector faults = new SimulatedFaultInjector(
                new FaultProperties(seed, 0.20, EnumSet.allOf(FaultPoint.class)));
        OrchestratedTransferService service = new OrchestratedTransferService(
                banks, faults, req -> FraudDecision.APPROVED, (id, outcome) -> {}, 3, 2L);

        List<TransferOutcome> outcomes = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            TransferRequest req = new TransferRequest(
                    "v2-seed-" + i, Bank.ALPHA, 1, Bank.BETA, 2, new BigDecimal("10.00"));
            outcomes.add(service.transfer(req).outcome());
        }
        recovery.recover(Duration.ZERO);
        return outcomes;
    }
}
