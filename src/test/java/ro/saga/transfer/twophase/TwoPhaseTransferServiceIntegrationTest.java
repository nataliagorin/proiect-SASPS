package ro.saga.transfer.twophase;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.AccountNotFoundException;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.bank.PreparedBranch;
import ro.saga.transfer.bank.PreparedTransactions;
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
import ro.saga.transfer.common.TransferService;
import ro.saga.transfer.common.TransferStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = "app.recovery.enabled=false")
class TwoPhaseTransferServiceIntegrationTest extends AbstractBankIntegrationTest {

    private static final BigDecimal FIFTY = new BigDecimal("50.00");
    private static final FraudCheckService APPROVE = request -> FraudDecision.APPROVED;
    private static final AuditService NO_AUDIT = (id, outcome) -> {
    };

    @Autowired
    private PreparedTransactions prepared;
    @Autowired
    private Banks banks;
    @Autowired
    private DecisionLog decisions;
    @Autowired
    private LedgerService ledger;
    @Autowired
    private Map<String, TransferService> variants;

    private LockHoldRecorder lockHolds;
    private TwoPhaseRecovery recovery;

    @BeforeEach
    void resetData() {
        ledger.resetData();
        lockHolds = new LockHoldRecorder();
        recovery = new TwoPhaseRecovery(prepared, decisions, false, 5000);
    }

    @Test
    void isRegisteredAsV4() {
        assertThat(variants.get("V4")).isInstanceOf(TwoPhaseTransferService.class);
    }

    @Test
    void commitsInBothDirections() {
        TwoPhaseTransferService service = service(FaultInjector.NONE, APPROVE);

        TransferResult toBeta = service.transfer(request("k-1", Bank.ALPHA, Bank.BETA, FIFTY));
        TransferResult toAlpha = service.transfer(request("k-2", Bank.BETA, Bank.ALPHA, FIFTY));

        assertThat(toBeta.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(toAlpha.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("950.00");
        assertThat(banks.of(Bank.BETA).balanceOf(2)).isEqualByComparingTo("1050.00");
        assertThat(banks.of(Bank.BETA).balanceOf(1)).isEqualByComparingTo("950.00");
        assertThat(banks.of(Bank.ALPHA).balanceOf(2)).isEqualByComparingTo("1050.00");
        assertConsistent();
        assertThat(lockHolds.drainMillis()).hasSize(2).allSatisfy(ms -> assertThat(ms).isPositive());
    }

    @Test
    void sourceRowIsFinalizedAndDestinationRowIsNot() {
        TransferResult result = service(FaultInjector.NONE, APPROVE).transfer(request("k-1", Bank.ALPHA, Bank.BETA, FIFTY));

        TransferRecord source = banks.of(Bank.ALPHA).findTransfer("k-1").orElseThrow();
        assertThat(source.id()).isEqualTo(result.transferId());
        assertThat(source.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(source.finalizedAt()).isNotNull();
        assertThat(banks.of(Bank.BETA).findTransfer("k-1").orElseThrow().finalizedAt()).isNull();
    }

    @Test
    void insufficientFundsWritesNothing() {
        TransferResult result = service(FaultInjector.NONE, APPROVE)
                .transfer(request("k-1", Bank.ALPHA, Bank.BETA, new BigDecimal("1000.01")));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_INSUFFICIENT_FUNDS);
        assertNothingHappened("k-1");
    }

    @Test
    void fraudRejectionRollsBackBeforeAnythingIsCommitted() {
        TransferResult result = service(FaultInjector.NONE, request -> FraudDecision.REJECTED)
                .transfer(request("k-1", Bank.ALPHA, Bank.BETA, FIFTY));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_FRAUD);
        assertThat(result.status()).isEqualTo(TransferStatus.FAILED);
        assertNothingHappened("k-1");
    }

    @Test
    void everyFaultBeforeTheDecisionAbortsCleanly() {
        for (FaultPoint point : Set.of(FaultPoint.AFTER_DEBIT, FaultPoint.AFTER_CREDIT, FaultPoint.FRAUD_TIMEOUT)) {
            ledger.resetData();
            FraudCheckService fraud = point == FaultPoint.FRAUD_TIMEOUT ? timeout() : APPROVE;

            TransferResult result = service(failAt(point), fraud).transfer(request("k-" + point, Bank.ALPHA, Bank.BETA, FIFTY));

            assertThat(result.outcome()).as(point.name()).isEqualTo(TransferOutcome.FAILED_TECHNICAL);
            assertThat(result.status()).as(point.name()).isEqualTo(TransferStatus.FAILED);
            assertNothingHappened("k-" + point);
        }
    }

    @Test
    void auditFailureKeepsTheTransferCommitted() {
        AuditService failingAudit = (id, outcome) -> {
            throw new BankUnavailableException("audit down");
        };
        TransferResult result = new TwoPhaseTransferService(prepared, banks, decisions, FaultInjector.NONE, APPROVE,
                failingAudit, lockHolds, 2000).transfer(request("k-1", Bank.ALPHA, Bank.BETA, FIFTY));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertConsistent();
    }

    @Test
    void failedRollbackLeavesPreparedTransactionsForRecovery() {
        FaultInjector faults = point -> {
            if (point == FaultPoint.AFTER_CREDIT || point == FaultPoint.DURING_COMPENSATION) {
                throw new BankUnavailableException("injected " + point);
            }
        };

        TransferResult result = service(faults, APPROVE).transfer(request("k-1", Bank.ALPHA, Bank.BETA, FIFTY));

        assertThat(result.status()).isEqualTo(TransferStatus.PENDING);
        assertThat(ledger.countPendingTransfers()).isEqualTo(2);
        assertThat(ledger.getTotalMoney()).isEqualByComparingTo(LedgerService.EXPECTED_TOTAL);

        assertThat(recovery.recover(Duration.ZERO)).isEqualTo(2);

        assertNothingHappened("k-1");
    }

    @Test
    void recoveryCommitsWhenTheDecisionWasLogged() {
        TransferRequest request = request("k-1", Bank.ALPHA, Bank.BETA, FIFTY);
        prepareBoth(request);
        decisions.decide("k-1", DecisionLog.Decision.COMMIT);

        assertThat(recovery.recover(Duration.ZERO)).isEqualTo(2);

        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("950.00");
        assertThat(banks.of(Bank.BETA).balanceOf(2)).isEqualByComparingTo("1050.00");
        assertConsistent();
    }

    @Test
    void recoveryAbortsWithoutADecisionAndTheCoordinatorCannotCommitLater() {
        prepareBoth(request("k-1", Bank.ALPHA, Bank.BETA, FIFTY));

        assertThat(recovery.recover(Duration.ZERO)).isEqualTo(2);

        assertNothingHappened("k-1");
        assertThat(decisions.decide("k-1", DecisionLog.Decision.COMMIT)).isEqualTo(DecisionLog.Decision.ABORT);
    }

    @Test
    void recoveryLeavesRecentTransactionsAlone() {
        prepareBoth(request("k-1", Bank.ALPHA, Bank.BETA, FIFTY));

        assertThat(recovery.recover(Duration.ofMinutes(1))).isZero();
        assertThat(ledger.countPendingTransfers()).isEqualTo(2);
    }

    @Test
    void replayReturnsTheFirstResultAndMovesMoneyOnce() {
        TwoPhaseTransferService service = service(FaultInjector.NONE, APPROVE);
        TransferRequest request = request("k-1", Bank.ALPHA, Bank.BETA, FIFTY);

        TransferResult first = service.transfer(request);
        TransferResult second = service.transfer(request);

        assertThat(second).isEqualTo(first);
        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("950.00");
    }

    @Test
    void concurrentRequestsWithTheSameKeyMoveMoneyOnce() throws Exception {
        TwoPhaseTransferService service = service(FaultInjector.NONE, APPROVE);
        TransferRequest request = request("same", Bank.ALPHA, Bank.BETA, FIFTY);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<TransferResult>> results = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return service.transfer(request);
            }));
        }
        start.countDown();
        for (Future<TransferResult> result : results) {
            result.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("950.00");
        assertThat(banks.of(Bank.BETA).balanceOf(2)).isEqualByComparingTo("1050.00");
        assertConsistent();
    }

    @Test
    void unknownDestinationAccountIsRejectedAndNothingStaysPrepared() {
        TwoPhaseTransferService service = service(FaultInjector.NONE, APPROVE);

        assertThatThrownBy(() -> service.transfer(new TransferRequest("k-1", Bank.ALPHA, 1, Bank.BETA, 999, FIFTY)))
                .isInstanceOf(AccountNotFoundException.class);
        assertNothingHappened("k-1");
    }

    @Test
    void manyThreadsWithFaultsNeverLoseOrCreateMoney() throws Exception {
        FaultInjector randomFaults = point -> {
            if (ThreadLocalRandom.current().nextDouble() < 0.1) {
                throw new BankUnavailableException("injected " + point);
            }
        };
        // A short lock timeout: opposite transfers on these few accounts deadlock across the two databases.
        TwoPhaseTransferService service = new TwoPhaseTransferService(prepared, banks, decisions, randomFaults,
                APPROVE, NO_AUDIT, lockHolds, 200);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> workers = new ArrayList<>();
        for (int thread = 0; thread < 8; thread++) {
            int t = thread;
            workers.add(pool.submit(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                for (int i = 0; i < 50; i++) {
                    boolean toBeta = random.nextBoolean();
                    service.transfer(new TransferRequest("s-" + t + "-" + i,
                            toBeta ? Bank.ALPHA : Bank.BETA, 1 + random.nextInt(5),
                            toBeta ? Bank.BETA : Bank.ALPHA, 1 + random.nextInt(5), BigDecimal.TEN));
                }
            }));
        }
        for (Future<?> worker : workers) {
            worker.get(120, TimeUnit.SECONDS);
        }
        pool.shutdown();

        recovery.recover(Duration.ZERO);

        assertConsistent();
        assertThat(ledger.countNegativeBalances()).isZero();
    }

    private TwoPhaseTransferService service(FaultInjector faults, FraudCheckService fraud) {
        return new TwoPhaseTransferService(prepared, banks, decisions, faults, fraud, NO_AUDIT, lockHolds, 2000);
    }

    private void prepareBoth(TransferRequest request) {
        try (PreparedBranch source = prepared.begin(request.fromBank(),
                TransactionIds.of(request.idempotencyKey(), request.fromBank()));
             PreparedBranch target = prepared.begin(request.toBank(),
                     TransactionIds.of(request.idempotencyKey(), request.toBank()))) {
            source.debitAndRecord(request);
            target.creditAndRecord(request);
            source.prepare();
            target.prepare();
        }
    }

    private void assertNothingHappened(String key) {
        assertThat(banks.of(Bank.ALPHA).findTransfer(key)).isEmpty();
        assertThat(banks.of(Bank.BETA).findTransfer(key)).isEmpty();
        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(banks.of(Bank.BETA).balanceOf(2)).isEqualByComparingTo("1000.00");
        assertConsistent();
    }

    private void assertConsistent() {
        assertThat(ledger.getTotalMoney()).isEqualByComparingTo(LedgerService.EXPECTED_TOTAL);
        assertThat(ledger.countPendingTransfers()).isZero();
    }

    private static FaultInjector failAt(FaultPoint failing) {
        return point -> {
            if (point == failing) {
                throw new BankUnavailableException("injected " + point);
            }
        };
    }

    private static FraudCheckService timeout() {
        return request -> {
            throw new BankUnavailableException("fraud check timed out");
        };
    }

    private static TransferRequest request(String key, Bank from, Bank to, BigDecimal amount) {
        return new TransferRequest(key, from, 1, to, 2, amount);
    }
}
