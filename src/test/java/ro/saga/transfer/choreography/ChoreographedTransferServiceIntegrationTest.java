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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@TestPropertySource(properties = "app.recovery.enabled=false")
class ChoreographedTransferServiceIntegrationTest extends AbstractBankIntegrationTest {

    private static final BigDecimal AMOUNT_100 = new BigDecimal("100.00");
    private static final long RESULT_TIMEOUT_MS = 10_000;
    private static final long SHORT_RESULT_TIMEOUT_MS = 300;
    private static final int MAX_COMPENSATION_ATTEMPTS = 3;
    private static final long COMPENSATION_BACKOFF_MS = 10;
    private static final int CONCURRENT_CALLERS = 16;
    private static final long UNKNOWN_ACCOUNT = 999_999;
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

    @BeforeEach
    void setUp() {
        ledger.resetData();
        bus = new TransferEventBus(new EventBusProperties(4, 1_000));
        alpha = banks.of(Bank.ALPHA);
        beta = banks.of(Bank.BETA);
    }

    @AfterEach
    void closeBus() {
        bus.close();
    }

    @Test
    void happyPathAlphaToBeta_completesAfterTheAudit() {
        ChoreographedTransferService service = defaultService();

        TransferResult result = service.transfer(alphaToBeta("happy-alpha", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(audits).hasValue(1);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        TransferRecord sourceRow = alpha.findTransfer(result.transferId()).orElseThrow();
        assertThat(sourceRow.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(sourceRow.finalizedAt()).isNotNull();
        assertThat(beta.findTransfer("happy-alpha")).isPresent();
        assertConsistent(service);
    }

    @Test
    void happyPathBetaToAlpha_completes() {
        ChoreographedTransferService service = defaultService();

        TransferResult result = service.transfer(
                new TransferRequest("happy-beta", Bank.BETA, 2, Bank.ALPHA, 1, AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("900.00");
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1100.00");
        assertThat(beta.findTransfer(result.transferId()).orElseThrow().status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(alpha.findTransfer("happy-beta")).isPresent();
        assertConsistent(service);
    }

    @Test
    void insufficientFunds_rejectsWithoutTouchingBalances() {
        ChoreographedTransferService service = defaultService();

        TransferResult result = service.transfer(alphaToBeta("insufficient", new BigDecimal("1500.00")));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_INSUFFICIENT_FUNDS);
        assertThat(result.status()).isEqualTo(TransferStatus.FAILED);
        assertThat(result.transferId()).isNull();
        assertThat(alpha.findTransfer("insufficient")).isEmpty();
        assertUntouchedBalances();
        assertConsistent(service);
    }

    @Test
    void fraudRejection_compensatesAndReturnsRejectedFraud() {
        ChoreographedTransferService service = createService(FaultInjector.NONE, request -> FraudDecision.REJECTED);

        TransferResult result = service.transfer(alphaToBeta("fraud", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_FRAUD);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        TransferRecord row = alpha.findTransfer(result.transferId()).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(row.failureReason()).isEqualTo(FraudRejected.REJECTED_BY_FRAUD_CHECK);
        assertThat(audits).hasValue(0);
        assertUntouchedBalances();
        assertConsistent(service);
    }

    @Test
    void faultAfterDebit_compensates() {
        ChoreographedTransferService service = createService(failingAt(FaultPoint.AFTER_DEBIT), APPROVE_ALL);

        TransferResult result = service.transfer(alphaToBeta("fault-after-debit", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPENSATED);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(beta.findTransfer("fault-after-debit")).isEmpty();
        assertUntouchedBalances();
        assertConsistent(service);
    }

    @Test
    void fraudTimeout_compensates() {
        FraudCheckService timingOut = request -> {
            throw new BankUnavailableException("Fraud service timed out");
        };
        ChoreographedTransferService service = createService(FaultInjector.NONE, timingOut);

        TransferResult result = service.transfer(alphaToBeta("fraud-timeout", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPENSATED);
        assertThat(result.message()).contains("Fraud service timed out");
        assertUntouchedBalances();
        assertConsistent(service);
    }

    @Test
    void faultAfterCredit_stillCompletesWithoutDoubleCredit() {
        ChoreographedTransferService service = createService(failingAt(FaultPoint.AFTER_CREDIT), APPROVE_ALL);

        TransferResult result = service.transfer(alphaToBeta("fault-after-credit", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    @Test
    void failedCredit_compensates() {
        ChoreographedTransferService service = defaultService();

        TransferResult result = service.transfer(
                new TransferRequest("credit-failed", Bank.ALPHA, 1, Bank.BETA, UNKNOWN_ACCOUNT, AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPENSATED);
        assertThat(alpha.findTransfer(result.transferId()).orElseThrow().status())
                .isEqualTo(TransferStatus.COMPENSATED);
        assertThat(beta.findTransfer("credit-failed")).isEmpty();
        assertUntouchedBalances();
        assertConsistent(service);
    }

    @Test
    void creditCommittedDespiteError_completesWithoutCompensation() {
        BankOperations betaFailingAfterCredit = mock(BankOperations.class, delegatesTo(beta));
        doAnswer(invocation -> {
            beta.creditOnce(invocation.getArgument(0));
            throw new BankUnavailableException("Connection lost after commit");
        }).when(betaFailingAfterCredit).creditOnce(any());
        ChoreographedTransferService service = createService(
                new Banks(List.of(alpha, betaFailingAfterCredit)), FaultInjector.NONE, APPROVE_ALL, RESULT_TIMEOUT_MS);

        TransferResult result = service.transfer(alphaToBeta("credit-committed", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    @Test
    void exhaustedCompensation_returnsAwaitingRecoveryWithoutWaitingForTheTimeout() {
        ChoreographedTransferService service = createService(
                failingAt(FaultPoint.AFTER_DEBIT, FaultPoint.DURING_COMPENSATION), APPROVE_ALL);
        long startedAt = System.nanoTime();

        TransferResult result = service.transfer(alphaToBeta("compensation-exhausted", AMOUNT_100));

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofMillis(RESULT_TIMEOUT_MS / 2));
        assertThat(result.outcome()).isEqualTo(TransferOutcome.FAILED_TECHNICAL);
        assertThat(result.status()).isEqualTo(TransferStatus.PENDING);
        TransferRecord row = alpha.findTransfer(result.transferId()).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.PENDING);
        assertThat(row.attemptCount()).isEqualTo(MAX_COMPENSATION_ATTEMPTS);
        assertMoneyInFlight(service, "100.00");

        assertThat(alpha.compensate(result.transferId(), "Recovered by the test")).isTrue();
        assertUntouchedBalances();
        assertConsistent(service);
    }

    @Test
    void missingFinalEvent_timesOutAsAwaitingRecovery() {
        new SourceBankParticipant(bus, banks, FaultInjector.NONE, MAX_COMPENSATION_ATTEMPTS, COMPENSATION_BACKOFF_MS)
                .register();
        new FraudParticipant(bus, FaultInjector.NONE, APPROVE_ALL).register();
        ChoreographedTransferService service = new ChoreographedTransferService(bus, banks, SHORT_RESULT_TIMEOUT_MS);
        service.register();

        TransferResult result = service.transfer(alphaToBeta("no-target", AMOUNT_100));

        assertThat(result.status()).isEqualTo(TransferStatus.PENDING);
        assertThat(result.transferId()).isNotNull();
        assertThat(result.message()).contains("No final event");
        assertMoneyInFlight(service, "100.00");

        assertThat(alpha.compensate(result.transferId(), "Recovered by the test")).isTrue();
        assertConsistent(service);
    }

    @Test
    void failingAudit_isRetriedAndTheTransferStaysCompleted() {
        AtomicInteger attempts = new AtomicInteger();
        AuditService failingAudit = (transferId, outcome) -> {
            attempts.incrementAndGet();
            throw new BankUnavailableException("Audit service unavailable");
        };
        ChoreographedTransferService service = createService(
                banks, FaultInjector.NONE, APPROVE_ALL, failingAudit, RESULT_TIMEOUT_MS);

        TransferResult result = service.transfer(alphaToBeta("audit-failure", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(attempts).hasValue(3);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    @Test
    void serialDuplicate_returnsTheFirstResultWithoutMovingMoneyOrAuditingAgain() {
        ChoreographedTransferService service = defaultService();
        TransferRequest request = alphaToBeta("duplicate-serial", AMOUNT_100);

        TransferResult first = service.transfer(request);
        TransferResult second = service.transfer(request);

        assertThat(first.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(second.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(second.transferId()).isEqualTo(first.transferId());
        assertThat(audits).hasValue(1);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    @Test
    void concurrentDuplicates_allGetTheSameResultAndMoneyMovesOnce() throws Exception {
        ChoreographedTransferService service = defaultService();
        TransferRequest request = alphaToBeta("duplicate-concurrent", AMOUNT_100);
        CountDownLatch start = new CountDownLatch(1);

        List<TransferResult> results;
        try (ExecutorService callers = Executors.newFixedThreadPool(CONCURRENT_CALLERS)) {
            List<Future<TransferResult>> futures = IntStream.range(0, CONCURRENT_CALLERS)
                    .mapToObj(caller -> callers.submit(() -> {
                        start.await();
                        return service.transfer(request);
                    }))
                    .toList();
            start.countDown();
            results = futures.stream().map(ChoreographedTransferServiceIntegrationTest::resultOf).toList();
        }

        assertThat(results).allSatisfy(result -> assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED));
        Set<Long> transferIds = Set.copyOf(results.stream().map(TransferResult::transferId).toList());
        assertThat(transferIds).hasSize(1);
        assertThat(audits).hasValue(1);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertConsistent(service);
    }

    private ChoreographedTransferService defaultService() {
        return createService(FaultInjector.NONE, APPROVE_ALL);
    }

    private ChoreographedTransferService createService(FaultInjector faults, FraudCheckService fraud) {
        return createService(banks, faults, fraud, RESULT_TIMEOUT_MS);
    }

    private ChoreographedTransferService createService(
            Banks participantBanks, FaultInjector faults, FraudCheckService fraud, long resultTimeoutMs) {
        return createService(participantBanks, faults, fraud, countingAudit, resultTimeoutMs);
    }

    private ChoreographedTransferService createService(
            Banks participantBanks, FaultInjector faults, FraudCheckService fraud, AuditService audit,
            long resultTimeoutMs) {
        new SourceBankParticipant(bus, participantBanks, faults, MAX_COMPENSATION_ATTEMPTS, COMPENSATION_BACKOFF_MS)
                .register();
        new FraudParticipant(bus, faults, fraud).register();
        new TargetBankParticipant(bus, participantBanks).register();
        new AuditParticipant(bus, audit).register();
        ChoreographedTransferService service =
                new ChoreographedTransferService(bus, participantBanks, resultTimeoutMs);
        service.register();
        return service;
    }

    private static FaultInjector failingAt(FaultPoint... points) {
        Set<FaultPoint> failing = Set.of(points);
        return point -> {
            if (failing.contains(point)) {
                throw new BankUnavailableException("Simulated failure at " + point);
            }
        };
    }

    private static TransferRequest alphaToBeta(String key, BigDecimal amount) {
        return new TransferRequest(key, Bank.ALPHA, 1, Bank.BETA, 2, amount);
    }

    private static TransferResult resultOf(Future<TransferResult> future) {
        try {
            return future.get(RESULT_TIMEOUT_MS * 2, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("A concurrent caller did not finish", e);
        }
    }

    private void assertUntouchedBalances() {
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
    }

    private void assertMoneyInFlight(ChoreographedTransferService service, String amount) {
        InvariantReport report = invariants.check();
        assertThat(report.pendingTransfers()).isEqualTo(1);
        assertThat(report.negativeBalances()).isZero();
        assertThat(report.moneyLost()).isEqualByComparingTo(amount);
        assertThat(ledger.getInFlightMoney()).isEqualByComparingTo(amount);
        assertThat(service.pendingResultCount()).isZero();
    }

    private void assertConsistent(ChoreographedTransferService service) {
        assertThat(invariants.check().isConsistent()).isTrue();
        assertThat(service.pendingResultCount()).isZero();
    }
}
