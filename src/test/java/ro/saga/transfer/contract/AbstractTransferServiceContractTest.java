package ro.saga.transfer.contract;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.InvariantReport;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.benchmark.AccountDistribution;
import ro.saga.transfer.benchmark.WorkloadGenerator;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferService;
import ro.saga.transfer.common.TransferStatus;
import ro.saga.transfer.fault.FaultProperties;
import ro.saga.transfer.fault.SimulatedFaultInjector;
import ro.saga.transfer.fraud.FraudProperties;
import ro.saga.transfer.fraud.SimulatedFraudCheckService;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * The acceptance rules of docs/contracts.md, checked the same way for every variant. The suite talks to the variant
 * only through its {@link TransferService} bean, the banks, the ledger and the simulated services.
 *
 * <p>A subclass names its bean, runs its recovery once, and switches on its own recovery flag (and off the one of
 * V1) with {@code @TestPropertySource}, as the "Recuperarea" table requires. A two-phase commit variant also
 * declares {@link CommitModel#TWO_PHASE}, which selects the expectations of the scenarios that end before its commit
 * decision; the invariants are the same for both models.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AbstractTransferServiceContractTest extends AbstractBankIntegrationTest {

    /** How a variant makes a transfer final: forward with compensations, or prepare everywhere and then commit. */
    public enum CommitModel {
        SAGA,
        TWO_PHASE
    }

    /** The recovery flags of the "Recuperarea" table; exactly one of them is on while a variant is tested. */
    static final List<String> RECOVERY_FLAGS = List.of(
            "app.recovery.enabled",
            "app.orchestration.recovery.enabled",
            "app.choreography.replay.enabled",
            "app.twophase.recovery.enabled");

    private static final long SEED = 42;
    private static final double LOAD_FAULT_RATE = 0.1;
    private static final double ALWAYS = 1.0;
    private static final int LOAD_THREADS = 16;
    private static final int LOAD_TRANSFERS = LOAD_THREADS * 1000;
    private static final int SERIAL_TRANSFERS = 500;
    private static final int SAME_KEY_CALLERS = 16;
    private static final int HOT_ACCOUNTS = 10;
    private static final double ZIPF_EXPONENT = 1.0;
    private static final int MIN_AMOUNT = 1;
    private static final int MAX_AMOUNT = 50;
    private static final long ALPHA_ACCOUNT = 1;
    private static final long BETA_ACCOUNT = 2;
    private static final BigDecimal AMOUNT = new BigDecimal("100.00");
    private static final Duration QUIESCENCE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration LOAD_QUIESCENCE_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration QUIESCENCE_POLL = Duration.ofMillis(200);
    private static final long LOAD_TIMEOUT_MINUTES = 10;

    /** The rows of the "Rezultat și stare" table: outcome, status at return, and whether the factory takes an id. */
    private record ContractRow(TransferOutcome outcome, TransferStatus status, boolean hasTransferId) {
    }

    private static final ContractRow COMPLETED = new ContractRow(
            TransferOutcome.COMPLETED, TransferStatus.COMPLETED, true);
    private static final ContractRow REJECTED_INSUFFICIENT_FUNDS = new ContractRow(
            TransferOutcome.REJECTED_INSUFFICIENT_FUNDS, TransferStatus.FAILED, false);
    private static final ContractRow REJECTED_FRAUD = new ContractRow(
            TransferOutcome.REJECTED_FRAUD, TransferStatus.COMPENSATED, true);
    private static final ContractRow REJECTED_FRAUD_BEFORE_COMMIT = new ContractRow(
            TransferOutcome.REJECTED_FRAUD, TransferStatus.FAILED, false);
    private static final ContractRow COMPENSATED = new ContractRow(
            TransferOutcome.COMPENSATED, TransferStatus.COMPENSATED, true);
    private static final ContractRow FAILED_BEFORE_DEBIT = new ContractRow(
            TransferOutcome.FAILED_TECHNICAL, TransferStatus.FAILED, false);
    private static final ContractRow AWAITING_RECOVERY = new ContractRow(
            TransferOutcome.FAILED_TECHNICAL, TransferStatus.PENDING, true);

    /** The scenarios whose expected result depends on the commit model. */
    private enum Scenario {
        FRAUD_REJECTION,
        FAULT_AFTER_DEBIT,
        FRAUD_CHECK_TIMEOUT,
        FAULT_AFTER_CREDIT
    }

    /** Where the money of the transfer is when the call returns. */
    private enum Effect {
        MONEY_MOVED,
        MONEY_RETURNED,
        NOTHING_COMMITTED
    }

    private record Expectation(ContractRow result, Effect effect) {
    }

    /** The rows of the "Rezultat și stare" table a model may return, and its answer to each {@link Scenario}. */
    private record CommitModelRules(Set<ContractRow> contractTable, Map<Scenario, Expectation> expectations) {
    }

    // In two-phase commit the point of no return is the commit decision, after the credit, so every scenario
    // below ends before it: nothing is committed and nothing may stay prepared.
    private static final Map<CommitModel, CommitModelRules> RULES = Map.of(
            CommitModel.SAGA, new CommitModelRules(
                    Set.of(COMPLETED, REJECTED_INSUFFICIENT_FUNDS, REJECTED_FRAUD, COMPENSATED,
                            FAILED_BEFORE_DEBIT, AWAITING_RECOVERY),
                    Map.of(
                            Scenario.FRAUD_REJECTION, new Expectation(REJECTED_FRAUD, Effect.MONEY_RETURNED),
                            Scenario.FAULT_AFTER_DEBIT, new Expectation(COMPENSATED, Effect.MONEY_RETURNED),
                            Scenario.FRAUD_CHECK_TIMEOUT, new Expectation(COMPENSATED, Effect.MONEY_RETURNED),
                            Scenario.FAULT_AFTER_CREDIT, new Expectation(COMPLETED, Effect.MONEY_MOVED))),
            CommitModel.TWO_PHASE, new CommitModelRules(
                    Set.of(COMPLETED, REJECTED_INSUFFICIENT_FUNDS, REJECTED_FRAUD_BEFORE_COMMIT,
                            FAILED_BEFORE_DEBIT, AWAITING_RECOVERY),
                    Map.of(
                            Scenario.FRAUD_REJECTION,
                            new Expectation(REJECTED_FRAUD_BEFORE_COMMIT, Effect.NOTHING_COMMITTED),
                            Scenario.FAULT_AFTER_DEBIT, new Expectation(FAILED_BEFORE_DEBIT, Effect.NOTHING_COMMITTED),
                            Scenario.FRAUD_CHECK_TIMEOUT,
                            new Expectation(FAILED_BEFORE_DEBIT, Effect.NOTHING_COMMITTED),
                            Scenario.FAULT_AFTER_CREDIT,
                            new Expectation(FAILED_BEFORE_DEBIT, Effect.NOTHING_COMMITTED))));

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Environment environment;

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    @Autowired
    private SimulatedFaultInjector faults;

    @Autowired
    private SimulatedFraudCheckService fraudCheck;

    private FaultProperties configuredFaults;
    private FraudProperties configuredFraudCheck;
    private TransferService service;

    /** The bean name of the variant: "V1", "V2", ... */
    protected abstract String variant();

    /** The recovery flag of the variant, from the "Recuperarea" table. */
    protected abstract String recoveryFlag();

    /** Runs the recovery mechanism of the variant once. */
    protected abstract void runRecovery();

    /** The commit model of the variant; every saga variant keeps the default. */
    protected CommitModel commitModel() {
        return CommitModel.SAGA;
    }

    @BeforeEach
    void startFromCleanBanks() {
        assertOnlyTheVariantRecoveryIsOn();
        configuredFaults = faults.properties();
        configuredFraudCheck = fraudCheck.properties();
        stopFaults();
        approveEveryTransfer();
        ledger.resetData();
        service = context.getBean(variant(), TransferService.class);
        assertThat(ledger.getTotalMoney()).isEqualByComparingTo(LedgerService.EXPECTED_TOTAL);
    }

    @AfterEach
    void restoreSimulatedServices() {
        faults.reconfigure(configuredFaults);
        fraudCheck.reconfigure(configuredFraudCheck);
    }

    // 1. Happy path

    @Test
    void transferFromAlphaToBetaCompletes() {
        TransferResult result = service.transfer(alphaToBeta("happy-alpha-beta"));

        assertResult(result, TransferOutcome.COMPLETED, TransferStatus.COMPLETED);
        assertMoneyMovedOnce(Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT);
        assertAcceptanceRulesAfterQuiescence();
    }

    @Test
    void transferFromBetaToAlphaCompletes() {
        TransferResult result = service.transfer(betaToAlpha("happy-beta-alpha"));

        assertResult(result, TransferOutcome.COMPLETED, TransferStatus.COMPLETED);
        assertMoneyMovedOnce(Bank.BETA, BETA_ACCOUNT, Bank.ALPHA, ALPHA_ACCOUNT);
        assertAcceptanceRulesAfterQuiescence();
    }

    // 2. Insufficient funds

    @Test
    void insufficientFundsAreRejectedWithoutWritingAnything() {
        BigDecimal moreThanTheBalance = LedgerService.INITIAL_BALANCE.add(new BigDecimal("0.01"));
        TransferRequest request = new TransferRequest(
                "insufficient", Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT, moreThanTheBalance);

        TransferResult result = service.transfer(request);

        assertResult(result, TransferOutcome.REJECTED_INSUFFICIENT_FUNDS, TransferStatus.FAILED);
        assertBalancesUnchanged();
        assertNoTransferRecorded(request.idempotencyKey());
        assertAcceptanceRulesAfterQuiescence();
    }

    // 3. Fraud rejection

    @Test
    void fraudRejectionReturnsTheMoney() {
        rejectTransfersFrom(ALPHA_ACCOUNT);

        TransferRequest request = alphaToBeta("fraud-rejected");

        assertExpected(Scenario.FRAUD_REJECTION, request, service.transfer(request));
        assertAcceptanceRulesAfterQuiescence();
    }

    // 4. One test per FaultPoint

    @Test
    void faultAfterDebitReturnsTheMoney() {
        injectFaults(ALWAYS, FaultPoint.AFTER_DEBIT);

        TransferRequest request = alphaToBeta("fault-after-debit");

        assertExpected(Scenario.FAULT_AFTER_DEBIT, request, service.transfer(request));
        assertAcceptanceRulesAfterQuiescence();
    }

    @Test
    void fraudCheckTimeoutReturnsTheMoney() {
        injectFaults(ALWAYS, FaultPoint.FRAUD_TIMEOUT);

        TransferRequest request = alphaToBeta("fault-fraud-timeout");

        assertExpected(Scenario.FRAUD_CHECK_TIMEOUT, request, service.transfer(request));
        assertAcceptanceRulesAfterQuiescence();
    }

    // In a saga the credit is the pivot: after it the transfer can only go forward. In two-phase commit the pivot is
    // the commit decision, which comes after the credit, so there the transfer is still rolled back.
    @Test
    void faultAfterCreditEndsOnTheSideOfThePivot() {
        injectFaults(ALWAYS, FaultPoint.AFTER_CREDIT);
        TransferRequest request = alphaToBeta("fault-after-credit");

        assertExpected(Scenario.FAULT_AFTER_CREDIT, request, service.transfer(request));
        assertAcceptanceRulesAfterQuiescence();
    }

    // AFTER_DEBIT starts the undo in every variant (a refund, or ROLLBACK PREPARED in two-phase commit), and
    // DURING_COMPENSATION makes every attempt of that undo fail.
    @Test
    void faultDuringCompensationLeavesTheTransferToRecovery() {
        injectFaults(ALWAYS, FaultPoint.AFTER_DEBIT, FaultPoint.DURING_COMPENSATION);

        TransferResult result = service.transfer(alphaToBeta("fault-during-compensation"));

        assertResult(result, TransferOutcome.FAILED_TECHNICAL, TransferStatus.PENDING);
        stopFaults();
        assertAcceptanceRulesAfterQuiescence();
        assertBalancesUnchanged();
    }

    @Test
    void auditFailureDoesNotUndoTheTransfer() {
        injectFaults(ALWAYS, FaultPoint.AUDIT_FAILURE);

        TransferResult result = service.transfer(alphaToBeta("fault-audit"));

        assertResult(result, TransferOutcome.COMPLETED, TransferStatus.COMPLETED);
        assertMoneyMovedOnce(Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT);
        assertAcceptanceRulesAfterQuiescence();
    }

    // 5. Idempotency (rule 4)

    @Test
    void sameKeyTwiceMovesTheMoneyOnce() {
        TransferRequest request = alphaToBeta("same-key-twice");

        TransferResult first = service.transfer(request);
        TransferResult second = service.transfer(request);

        assertResult(first, TransferOutcome.COMPLETED, TransferStatus.COMPLETED);
        assertThat(second).as("the repeated request reports the first one").isEqualTo(first);
        assertMoneyMovedOnce(Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT);
        assertAcceptanceRulesAfterQuiescence();
    }

    @Test
    void sameKeyFromSixteenThreadsMovesTheMoneyOnce() throws Exception {
        TransferRequest request = alphaToBeta("same-key-sixteen-threads");
        CountDownLatch startTogether = new CountDownLatch(1);
        List<Callable<TransferResult>> callers = new ArrayList<>();
        for (int caller = 0; caller < SAME_KEY_CALLERS; caller++) {
            callers.add(() -> {
                startTogether.await();
                return service.transfer(request);
            });
        }

        List<TransferResult> results = runTogether(callers, startTogether);

        assertThat(results).allSatisfy(result ->
                assertResult(result, TransferOutcome.COMPLETED, TransferStatus.COMPLETED));
        assertThat(results).extracting(TransferResult::transferId).containsOnly(results.getFirst().transferId());
        assertMoneyMovedOnce(Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT);
        assertAcceptanceRulesAfterQuiescence();
    }

    // 6. Crash mid-flow (rule 5): the variant never runs these transfers, it only finds what the crash left behind.

    @Test
    void crashAfterTheDebitIsRefundedByRecovery() {
        simulateCrashAfterDebit(alphaToBeta("crash-after-debit"));

        assertAcceptanceRulesAfterQuiescence();
        assertBalancesUnchanged();
    }

    @Test
    void crashAfterTheCreditIsCompletedByRecovery() {
        simulateCrashAfterCredit(alphaToBeta("crash-after-credit"));

        assertAcceptanceRulesAfterQuiescence();
        assertMoneyMovedOnce(Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT);
    }

    /**
     * Leaves the state of a process that crashed right after the debit, using only the operations of {@code bank}.
     * The default is a PENDING row in the source bank with no credit in the target, the state every saga variant
     * can leave. A two-phase commit variant never writes PENDING rows, so it overrides this (and
     * {@link #simulateCrashAfterCredit}) with orphan prepared transactions.
     */
    protected void simulateCrashAfterDebit(TransferRequest request) {
        bank(request.fromBank()).debitAndRecordPending(request);
    }

    /**
     * Leaves the state of a process that crashed after the credit but before marking the transfer completed. The
     * default is a PENDING row in the source bank and the credit row in the target.
     */
    protected void simulateCrashAfterCredit(TransferRequest request) {
        bank(request.fromBank()).debitAndRecordPending(request);
        bank(request.toBank()).creditOnce(request);
    }

    // 7. Load with faults on every point (rules 1-3)

    @Test
    void sixteenThreadsWithTenPercentFaultsEndConsistent() throws Exception {
        injectFaults(LOAD_FAULT_RATE);
        List<List<TransferRequest>> workload = workload(LOAD_THREADS, LOAD_TRANSFERS, "load");
        Map<String, TransferResult> results = new ConcurrentHashMap<>();
        List<Callable<TransferResult>> callers = new ArrayList<>();
        for (List<TransferRequest> transfers : workload) {
            callers.add(() -> {
                transfers.forEach(request -> results.put(request.idempotencyKey(), service.transfer(request)));
                return null;
            });
        }

        runTogether(callers, new CountDownLatch(0));

        assertThat(results).hasSize(LOAD_TRANSFERS);
        assertThat(results.values()).allSatisfy(this::assertInContractTable);
        assertAcceptanceRulesAfterQuiescence(LOAD_QUIESCENCE_TIMEOUT);
    }

    // 8. Reproducibility (rule 6)

    /*
     * One caller only. Today SimulatedFaultInjector seeds one random sequence per thread, so a fault lands on the
     * same transfer in two runs only if every thread handles the same transfers in the same order. With concurrent
     * callers that holds for V1 (faults are drawn on the caller thread) but not for V3, whose bus threads serve the
     * transfers of all callers in an order that depends on timing. A per-transfer seed (seed, key, FaultPoint,
     * attempt) would make the concurrent form reproducible for every variant; that change is a team decision.
     */
    @Test
    void sameSeedOnOneCallerGivesTheSameResultForEveryTransfer() {
        List<TransferRequest> transfers = workload(1, SERIAL_TRANSFERS, "serial").getFirst();

        Map<String, ContractRow> firstRun = runSerially(transfers);
        Map<String, ContractRow> secondRun = runSerially(transfers);

        assertThat(secondRun).isEqualTo(firstRun);
    }

    private Map<String, ContractRow> runSerially(List<TransferRequest> transfers) {
        ledger.resetData();
        injectFaults(LOAD_FAULT_RATE);
        Map<String, ContractRow> results = new LinkedHashMap<>();
        for (TransferRequest request : transfers) {
            results.put(request.idempotencyKey(), rowOf(service.transfer(request)));
        }
        assertAcceptanceRulesAfterQuiescence();
        return results;
    }

    // Helpers

    /** Waits until nothing is PENDING, running the variant recovery between checks, then checks rules 1-3. */
    protected void assertAcceptanceRulesAfterQuiescence() {
        assertAcceptanceRulesAfterQuiescence(QUIESCENCE_TIMEOUT);
    }

    private void assertAcceptanceRulesAfterQuiescence(Duration timeout) {
        awaitQuiescence(timeout);
        InvariantReport report = invariants.check();
        assertThat(report.moneyLost()).as("rule 1: money lost, %s", report).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(report.negativeBalances()).as("rule 2: negative balances, %s", report).isZero();
        assertThat(report.pendingTransfers()).as("rule 3: transfers left PENDING, %s", report).isZero();
    }

    private void awaitQuiescence(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (ledger.countPendingTransfers() > 0) {
            if (System.nanoTime() > deadline) {
                fail("%d transfers still PENDING after %s of recovery", ledger.countPendingTransfers(), timeout);
            }
            runRecovery();
            sleep(QUIESCENCE_POLL);
        }
    }

    private void assertOnlyTheVariantRecoveryIsOn() {
        assertThat(RECOVERY_FLAGS).as("recoveryFlag() must be one of the contract flags").contains(recoveryFlag());
        Map<String, Boolean> flags = RECOVERY_FLAGS.stream().collect(Collectors.toMap(
                flag -> flag, flag -> environment.getProperty(flag, Boolean.class, false)));
        Map<String, Boolean> expected = RECOVERY_FLAGS.stream().collect(Collectors.toMap(
                flag -> flag, flag -> flag.equals(recoveryFlag())));
        assertThat(flags).as("only the recovery of %s may be on", variant()).isEqualTo(expected);
    }

    private void assertResult(TransferResult result, TransferOutcome outcome, TransferStatus status) {
        assertThat(result.outcome()).as("outcome of %s", result).isEqualTo(outcome);
        assertThat(result.status()).as("status of %s", result).isEqualTo(status);
        assertInContractTable(result);
    }

    private void assertInContractTable(TransferResult result) {
        assertThat(rules().contractTable())
                .as("%s matches a row of the \"Rezultat și stare\" table for %s", result, commitModel())
                .contains(rowOf(result));
    }

    /** Checks the result and the money of an alpha-to-beta transfer against the expectation of the commit model. */
    private void assertExpected(Scenario scenario, TransferRequest request, TransferResult result) {
        Expectation expected = rules().expectations().get(scenario);
        assertThat(rowOf(result)).as("%s of %s for %s", scenario, result, commitModel()).isEqualTo(expected.result());
        switch (expected.effect()) {
            case MONEY_MOVED -> assertMoneyMovedOnce(Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT);
            case MONEY_RETURNED -> assertBalancesUnchanged();
            case NOTHING_COMMITTED -> {
                assertThat(ledger.countPendingTransfers()).as("transactions left prepared").isZero();
                assertNoTransferRecorded(request.idempotencyKey());
                assertBalancesUnchanged();
            }
        }
    }

    private CommitModelRules rules() {
        return RULES.get(commitModel());
    }

    private static ContractRow rowOf(TransferResult result) {
        return new ContractRow(result.outcome(), result.status(), result.transferId() != null);
    }

    private void assertMoneyMovedOnce(Bank fromBank, long fromAccount, Bank toBank, long toAccount) {
        assertThat(balanceOf(fromBank, fromAccount))
                .isEqualByComparingTo(LedgerService.INITIAL_BALANCE.subtract(AMOUNT));
        assertThat(balanceOf(toBank, toAccount)).isEqualByComparingTo(LedgerService.INITIAL_BALANCE.add(AMOUNT));
    }

    private void assertBalancesUnchanged() {
        assertThat(balanceOf(Bank.ALPHA, ALPHA_ACCOUNT)).isEqualByComparingTo(LedgerService.INITIAL_BALANCE);
        assertThat(balanceOf(Bank.BETA, BETA_ACCOUNT)).isEqualByComparingTo(LedgerService.INITIAL_BALANCE);
        assertThat(ledger.getTotalMoney()).isEqualByComparingTo(LedgerService.EXPECTED_TOTAL);
    }

    private void assertNoTransferRecorded(String idempotencyKey) {
        for (Bank bank : Bank.values()) {
            assertThat(bank(bank).findTransfer(idempotencyKey)).as("transfer row in %s", bank).isEmpty();
        }
    }

    private void injectFaults(double rate, FaultPoint... points) {
        Set<FaultPoint> active = points.length == 0 ? EnumSet.allOf(FaultPoint.class) : EnumSet.of(points[0], points);
        faults.reconfigure(new FaultProperties(SEED, rate, active));
    }

    private void stopFaults() {
        faults.reconfigure(new FaultProperties(SEED, 0, Set.of()));
    }

    private void approveEveryTransfer() {
        fraudCheck.reconfigure(new FraudProperties(0, null, Set.of()));
    }

    private void rejectTransfersFrom(long account) {
        fraudCheck.reconfigure(new FraudProperties(0, null, Set.of(account)));
    }

    private static List<TransferResult> runTogether(List<Callable<TransferResult>> callers, CountDownLatch start)
            throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(callers.size());
        try {
            List<Future<TransferResult>> futures = new ArrayList<>();
            callers.forEach(caller -> futures.add(executor.submit(caller)));
            start.countDown();
            List<TransferResult> results = new ArrayList<>();
            for (Future<TransferResult> future : futures) {
                results.add(future.get(LOAD_TIMEOUT_MINUTES, TimeUnit.MINUTES));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static List<List<TransferRequest>> workload(int threads, int transfers, String keyPrefix) {
        return new WorkloadGenerator(AccountDistribution.UNIFORM, HOT_ACCOUNTS, ZIPF_EXPONENT, MIN_AMOUNT, MAX_AMOUNT)
                .generate(SEED, 1, threads, transfers, keyPrefix);
    }

    private BigDecimal balanceOf(Bank bank, long account) {
        return bank(bank).balanceOf(account);
    }

    private BankOperations bank(Bank bank) {
        return banks.of(bank);
    }

    private static TransferRequest alphaToBeta(String key) {
        return new TransferRequest(key, Bank.ALPHA, ALPHA_ACCOUNT, Bank.BETA, BETA_ACCOUNT, AMOUNT);
    }

    private static TransferRequest betaToAlpha(String key) {
        return new TransferRequest(key, Bank.BETA, BETA_ACCOUNT, Bank.ALPHA, ALPHA_ACCOUNT, AMOUNT);
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("Interrupted while waiting for quiescence");
        }
    }
}
