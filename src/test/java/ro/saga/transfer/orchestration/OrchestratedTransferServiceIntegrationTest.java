package ro.saga.transfer.orchestration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.AccountNotFoundException;
import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.InvariantChecker;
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
import ro.saga.transfer.common.TransferService;
import ro.saga.transfer.common.TransferStatus;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = "app.recovery.enabled=false")
class OrchestratedTransferServiceIntegrationTest extends AbstractBankIntegrationTest {

    private static final BigDecimal AMOUNT_100 = new BigDecimal("100.00");

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    @Autowired
    @Qualifier("V2")
    private TransferService springV2Bean;

    private BankOperations alpha;
    private BankOperations beta;

    @BeforeEach
    void resetData() {
        ledger.resetData();
        alpha = banks.of(Bank.ALPHA);
        beta = banks.of(Bank.BETA);
    }

    private OrchestratedTransferService createService(
            FaultInjector faults, FraudCheckService fraud, AuditService audit) {
        return new OrchestratedTransferService(banks, faults, fraud, audit, 3, 10L);
    }

    private OrchestratedTransferService defaultService() {
        return createService(FaultInjector.NONE, req -> FraudDecision.APPROVED, (id, outcome) -> {});
    }

    private static TransferRequest request(String key, BigDecimal amount) {
        return new TransferRequest(key, Bank.ALPHA, 1, Bank.BETA, 2, amount);
    }

    @Test
    void springBeanV2_isWiredAndCompletesTransfer() {
        TransferResult result = springV2Bean.transfer(request("v2-bean-1", AMOUNT_100));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void insufficientFunds_rejectsWithoutWritingAnyRow() {
        TransferResult result = defaultService().transfer(request("v2-insuff-1", new BigDecimal("5000.00")));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_INSUFFICIENT_FUNDS);
        assertThat(result.status()).isEqualTo(TransferStatus.FAILED);
        assertThat(result.transferId()).isNull();
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertThat(alpha.findTransfer("v2-insuff-1")).isEmpty();
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void missingSourceAccount_propagatesAccountNotFoundWithoutSideEffects() {
        TransferRequest req = new TransferRequest("v2-no-src", Bank.ALPHA, 99999L, Bank.BETA, 2, AMOUNT_100);

        assertThatThrownBy(() -> defaultService().transfer(req))
                .isInstanceOf(AccountNotFoundException.class);
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void fraudRejection_compensatesDebitAndReturnsRejectedFraud() {
        OrchestratedTransferService service = createService(
                FaultInjector.NONE, req -> FraudDecision.REJECTED, (id, outcome) -> {});

        TransferResult result = service.transfer(request("v2-fraud-1", AMOUNT_100));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_FRAUD);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertThat(alpha.findTransfer(result.transferId()).orElseThrow().status())
                .isEqualTo(TransferStatus.COMPENSATED);
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void afterDebitFault_compensatesDebitAndPreservesInvariants() {
        FaultInjector failAfterDebit = point -> {
            if (point == FaultPoint.AFTER_DEBIT) {
                throw new BankUnavailableException("Simulated crash after debit");
            }
        };
        OrchestratedTransferService service = createService(
                failAfterDebit, req -> FraudDecision.APPROVED, (id, outcome) -> {});

        TransferResult result = service.transfer(request("v2-after-debit", AMOUNT_100));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPENSATED);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void fraudTimeout_compensatesDebit() {
        FraudCheckService timeoutFraud = req -> {
            throw new BankUnavailableException("Fraud service timeout");
        };
        OrchestratedTransferService service = createService(FaultInjector.NONE, timeoutFraud, (id, outcome) -> {});

        TransferResult result = service.transfer(request("v2-fraud-timeout", AMOUNT_100));

        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPENSATED);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void afterCreditFault_verifiesTargetAndCompletesWithoutDoubleCredit() {
        FaultInjector failAfterCredit = point -> {
            if (point == FaultPoint.AFTER_CREDIT) {
                throw new BankUnavailableException("Network drop after credit");
            }
        };
        OrchestratedTransferService service = createService(
                failAfterCredit, req -> FraudDecision.APPROVED, (id, outcome) -> {});

        TransferResult result = service.transfer(request("v2-after-credit", AMOUNT_100));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void duringCompensationTransientFault_retriesAndCompensates() {
        AtomicInteger compFaults = new AtomicInteger();
        FaultInjector transientComp = point -> {
            if (point == FaultPoint.AFTER_DEBIT) {
                throw new BankUnavailableException("After debit");
            }
            if (point == FaultPoint.DURING_COMPENSATION && compFaults.incrementAndGet() <= 2) {
                throw new BankUnavailableException("Transient compensation error");
            }
        };
        OrchestratedTransferService service = createService(
                transientComp, req -> FraudDecision.APPROVED, (id, outcome) -> {});

        TransferResult result = service.transfer(request("v2-comp-retry", AMOUNT_100));

        assertThat(compFaults).hasValue(3);
        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPENSATED);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void duringCompensationPersistentFault_exhaustsRetriesAndLeavesPending() {
        FaultInjector persistentComp = point -> {
            if (point == FaultPoint.AFTER_DEBIT || point == FaultPoint.DURING_COMPENSATION) {
                throw new BankUnavailableException("Persistent compensation error");
            }
        };
        OrchestratedTransferService service = createService(
                persistentComp, req -> FraudDecision.APPROVED, (id, outcome) -> {});

        TransferResult result = service.transfer(request("v2-comp-exhausted", AMOUNT_100));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.outcome()).isEqualTo(TransferOutcome.FAILED_TECHNICAL);
        assertThat(result.status()).isEqualTo(TransferStatus.PENDING);
        Optional<TransferRecord> row = alpha.findTransfer(result.transferId());
        assertThat(row).isPresent();
        assertThat(row.get().status()).isEqualTo(TransferStatus.PENDING);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
    }

    @Test
    void auditFailure_doesNotUndoCompletedTransfer() {
        AuditService failingAudit = (id, outcome) -> {
            throw new BankUnavailableException("Audit unavailable");
        };
        OrchestratedTransferService service = createService(
                FaultInjector.NONE, req -> FraudDecision.APPROVED, failingAudit);

        TransferResult result = service.transfer(request("v2-audit-fail", AMOUNT_100));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPLETED);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void duplicateIdempotencyKey_movesMoneyOnlyOnce() {
        OrchestratedTransferService service = defaultService();
        TransferRequest req = request("v2-idem-1", AMOUNT_100);

        TransferResult first = service.transfer(req);
        TransferResult second = service.transfer(req);

        assertThat(first.isSuccess()).isTrue();
        assertThat(second.isSuccess()).isTrue();
        assertThat(second.transferId()).isEqualTo(first.transferId());
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1100.00");
        assertThat(invariants.check().isConsistent()).isTrue();
    }
}
