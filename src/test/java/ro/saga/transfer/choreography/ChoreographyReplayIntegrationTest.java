package ro.saga.transfer.choreography;

import org.junit.jupiter.api.AfterEach;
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
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.BankUnavailableException;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.FraudCheckService;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * A "crash" is a source row written straight through the bank: the participants are subscribed, but no event of the
 * transfer was ever published, as after a restart that lost the in-memory bus.
 */
@TestPropertySource(properties = "app.recovery.enabled=false")
class ChoreographyReplayIntegrationTest extends AbstractBankIntegrationTest {

    private static final BigDecimal AMOUNT_100 = new BigDecimal("100.00");
    private static final long RESULT_TIMEOUT_MS = 10_000;
    private static final long STALE_AFTER_MS =
            ChoreographyReplay.MIN_STALENESS_TO_RESULT_TIMEOUT_RATIO * RESULT_TIMEOUT_MS;
    private static final int MAX_COMPENSATION_ATTEMPTS = 3;
    private static final long COMPENSATION_BACKOFF_MS = 10;
    private static final long WAIT_SECONDS = 10;
    private static final FraudCheckService APPROVE_ALL = request -> FraudDecision.APPROVED;

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    private TransferEventBus bus;
    private BankOperations alpha;
    private BankOperations beta;
    private final AtomicInteger audits = new AtomicInteger();
    private final AuditService countingAudit = (transferId, outcome) -> audits.incrementAndGet();
    private final Semaphore finalEvents = new Semaphore(0);

    @BeforeEach
    void setUp() {
        ledger.resetData();
        bus = newBus();
        alpha = banks.of(Bank.ALPHA);
        beta = banks.of(Bank.BETA);
    }

    @AfterEach
    void closeBus() {
        bus.close();
    }

    @Test
    void crashAfterDebit_isCompensatedOnceLikeTheV1RecoveryJob() {
        ChoreographedTransferService service = startSaga(banks, FaultInjector.NONE, APPROVE_ALL);
        ChoreographyReplay replay = replay(banks, service);
        long transferId = alpha.debitAndRecordPending(alphaToBeta("crash-after-debit", 1, 2));

        assertThat(replay.replayOlderThan(Duration.ZERO)).isEqualTo(1);
        awaitFinalEvents(1);

        TransferRecord row = alpha.findTransfer(transferId).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(row.failureReason()).isEqualTo(ReplayCompensationRequested.RECOVERED_NO_CREDIT);
        assertThat(row.attemptCount()).isZero();
        assertThat(beta.findTransfer("crash-after-debit")).isEmpty();
        assertThat(audits).hasValue(0);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertConsistent(service);
    }

    @Test
    void crashAfterCredit_completesAndAuditsWithoutRefund() {
        ChoreographedTransferService service = startSaga(banks, FaultInjector.NONE, APPROVE_ALL);
        ChoreographyReplay replay = replay(banks, service);
        TransferRequest request = new TransferRequest("crash-after-credit", Bank.BETA, 2, Bank.ALPHA, 1, AMOUNT_100);
        long transferId = beta.debitAndRecordPending(request);
        alpha.creditOnce(request);

        assertThat(replay.replayOlderThan(Duration.ZERO)).isEqualTo(1);
        awaitFinalEvents(1);

        assertThat(beta.findTransfer(transferId).orElseThrow().status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(audits).hasValue(1);
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("900.00");
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    @Test
    void exhaustedCompensation_isClosedByOneReplayAttemptWithoutInjectedFaults() {
        ChoreographedTransferService service = startSaga(
                banks, failingAt(FaultPoint.AFTER_DEBIT, FaultPoint.DURING_COMPENSATION), APPROVE_ALL);
        ChoreographyReplay replay = replay(banks, service);
        TransferResult result = service.transfer(alphaToBeta("compensation-exhausted", 1, 2));
        assertThat(result.status()).isEqualTo(TransferStatus.PENDING);

        assertThat(replay.replayOlderThan(Duration.ZERO)).isEqualTo(1);
        awaitFinalEvents(1);

        TransferRecord row = alpha.findTransfer(result.transferId()).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(row.attemptCount()).isEqualTo(MAX_COMPENSATION_ATTEMPTS);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertConsistent(service);
    }

    @Test
    void replayRunTwiceOnTheSameRows_movesTheMoneyOnce() {
        // Subscribed before the participants, the gate holds both replays queued until the second run has read the rows.
        CountDownLatch gate = new CountDownLatch(1);
        bus.subscribe(Credited.class, event -> awaitQuietly(gate));
        bus.subscribe(ReplayCompensationRequested.class, event -> awaitQuietly(gate));
        ChoreographedTransferService service = startSaga(banks, FaultInjector.NONE, APPROVE_ALL);
        ChoreographyReplay replay = replay(banks, service);
        alpha.debitAndRecordPending(alphaToBeta("twice-no-credit", 1, 2));
        TransferRequest credited = alphaToBeta("twice-credited", 3, 4);
        alpha.debitAndRecordPending(credited);
        beta.creditOnce(credited);

        assertThat(replay.replayOlderThan(Duration.ZERO)).isEqualTo(2);
        assertThat(replay.replayOlderThan(Duration.ZERO)).isEqualTo(2);
        gate.countDown();
        awaitFinalEvents(4);

        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertThat(alpha.balanceOf(3)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(4)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    @Test
    void replayWhileTheSagaIsRunning_skipsTheKeyInFlight() throws Exception {
        CountDownLatch inFraudCheck = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FraudCheckService blockingFraud = request -> {
            inFraudCheck.countDown();
            awaitQuietly(release);
            return FraudDecision.APPROVED;
        };
        ChoreographedTransferService service = startSaga(banks, FaultInjector.NONE, blockingFraud);
        ChoreographyReplay replay = replay(banks, service);
        TransferRequest request = alphaToBeta("in-flight", 1, 2);

        try (ExecutorService caller = Executors.newSingleThreadExecutor()) {
            Future<TransferResult> running = caller.submit(() -> service.transfer(request));
            assertThat(inFraudCheck.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            assertThat(replay.replayOlderThan(Duration.ZERO)).isZero();
            assertThat(alpha.findTransfer("in-flight").orElseThrow().status()).isEqualTo(TransferStatus.PENDING);

            release.countDown();
            assertThat(running.get(WAIT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(TransferOutcome.COMPLETED);
        }

        assertThat(audits).hasValue(1);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    @Test
    void rowNewerThanTheThreshold_isNotTouched() {
        ChoreographedTransferService service = startSaga(banks, FaultInjector.NONE, APPROVE_ALL);
        ChoreographyReplay replay = replay(banks, service);
        long transferId = alpha.debitAndRecordPending(alphaToBeta("fresh", 1, 2));

        assertThat(replay.runOnce()).isZero();

        assertThat(alpha.findTransfer(transferId).orElseThrow().status()).isEqualTo(TransferStatus.PENDING);
        assertMoneyInFlight("100.00");
    }

    @Test
    void failedTargetCheck_leavesTheRowPendingForTheNextRun() {
        ChoreographedTransferService service = startSaga(banks, FaultInjector.NONE, APPROVE_ALL);
        BankOperations unreachableBeta = mock(BankOperations.class, delegatesTo(beta));
        doThrow(new BankUnavailableException("Beta Bank unavailable")).when(unreachableBeta).findTransfer(anyString());
        ChoreographyReplay blindReplay = replay(new Banks(List.of(alpha, unreachableBeta)), service);
        long transferId = alpha.debitAndRecordPending(alphaToBeta("target-unreachable", 1, 2));

        assertThat(blindReplay.replayOlderThan(Duration.ZERO)).isZero();

        assertThat(alpha.findTransfer(transferId).orElseThrow().status()).isEqualTo(TransferStatus.PENDING);
        assertMoneyInFlight("100.00");

        assertThat(replay(banks, service).replayOlderThan(Duration.ZERO)).isEqualTo(1);
        awaitFinalEvents(1);
        assertThat(alpha.findTransfer(transferId).orElseThrow().status()).isEqualTo(TransferStatus.COMPENSATED);
        assertConsistent(service);
    }

    @Test
    void failedReplayRefund_leavesTheRowPendingWithoutRecoveryNeeded() {
        BankOperations failingAlpha = mock(BankOperations.class, delegatesTo(alpha));
        doThrow(new BankUnavailableException("Alpha Bank unavailable"))
                .when(failingAlpha).compensate(anyLong(), anyString());
        ChoreographedTransferService service =
                startSaga(new Banks(List.of(failingAlpha, beta)), FaultInjector.NONE, APPROVE_ALL);
        AtomicInteger recoveryNeeded = new AtomicInteger();
        bus.subscribe(RecoveryNeeded.class, event -> recoveryNeeded.incrementAndGet());
        long transferId = alpha.debitAndRecordPending(alphaToBeta("refund-fails", 1, 2));

        assertThat(replay(banks, service).replayOlderThan(Duration.ZERO)).isEqualTo(1);
        // The failed refund publishes nothing, so closing the bus waits for the whole replay.
        bus.close();

        TransferRecord row = alpha.findTransfer(transferId).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.PENDING);
        assertThat(row.attemptCount()).isZero();
        assertThat(recoveryNeeded).hasValue(0);
        assertMoneyInFlight("100.00");

        bus = newBus();
        ChoreographedTransferService recovered = startSaga(banks, FaultInjector.NONE, APPROVE_ALL);
        assertThat(replay(banks, recovered).replayOlderThan(Duration.ZERO)).isEqualTo(1);
        awaitFinalEvents(1);
        assertThat(alpha.findTransfer(transferId).orElseThrow().status()).isEqualTo(TransferStatus.COMPENSATED);
        assertConsistent(recovered);
    }

    @Test
    void stalenessBelowTwiceTheResultTimeout_isRejectedAtStartup() {
        ChoreographedTransferService service = startSaga(banks, FaultInjector.NONE, APPROVE_ALL);

        assertThatThrownBy(() -> new ChoreographyReplay(bus, banks, service, false, STALE_AFTER_MS - 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.choreography.replay.stale-after-ms");
    }

    private ChoreographedTransferService startSaga(Banks participantBanks, FaultInjector faults, FraudCheckService fraud) {
        new SourceBankParticipant(bus, participantBanks, faults, MAX_COMPENSATION_ATTEMPTS, COMPENSATION_BACKOFF_MS)
                .register();
        new FraudParticipant(bus, faults, fraud).register();
        new TargetBankParticipant(bus, participantBanks).register();
        new AuditParticipant(bus, countingAudit).register();
        ChoreographedTransferService service = new ChoreographedTransferService(bus, participantBanks, RESULT_TIMEOUT_MS);
        service.register();
        bus.subscribe(Audited.class, event -> finalEvents.release());
        bus.subscribe(Compensated.class, event -> finalEvents.release());
        bus.subscribe(AlreadyProcessed.class, event -> finalEvents.release());
        return service;
    }

    private ChoreographyReplay replay(Banks replayBanks, ChoreographedTransferService service) {
        return new ChoreographyReplay(bus, replayBanks, service, false, STALE_AFTER_MS);
    }

    // Every replayed event ends in exactly one of these, once the money has moved and the audit has run.
    private void awaitFinalEvents(int expected) {
        try {
            assertThat(finalEvents.tryAcquire(expected, WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the replay", e);
        }
    }

    private static TransferEventBus newBus() {
        return new TransferEventBus(new EventBusProperties(4, WAIT_SECONDS * 1_000));
    }

    private static FaultInjector failingAt(FaultPoint... points) {
        Set<FaultPoint> failing = Set.of(points);
        return point -> {
            if (failing.contains(point)) {
                throw new BankUnavailableException("Simulated failure at " + point);
            }
        };
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The test never opened the gate");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting at the gate", e);
        }
    }

    private static TransferRequest alphaToBeta(String key, long fromAccount, long toAccount) {
        return new TransferRequest(key, Bank.ALPHA, fromAccount, Bank.BETA, toAccount, AMOUNT_100);
    }

    private void assertMoneyInFlight(String amount) {
        InvariantReport report = invariants.check();
        assertThat(report.pendingTransfers()).isEqualTo(1);
        assertThat(report.negativeBalances()).isZero();
        assertThat(report.moneyLost()).isEqualByComparingTo(amount);
    }

    private void assertConsistent(ChoreographedTransferService service) {
        assertThat(invariants.check().isConsistent()).isTrue();
        assertThat(service.pendingResultCount()).isZero();
    }
}
