package ro.saga.transfer.orchestration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.BankOperations;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.BankUnavailableException;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferStatus;

import java.math.BigDecimal;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "app.recovery.enabled=false")
class OrchestratorRecoveryIntegrationTest extends AbstractBankIntegrationTest {

    private static final BigDecimal AMOUNT_150 = new BigDecimal("150.00");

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
    void recoveryFlag_isDisabledByDefaultPerContractD4() {
        assertThat(recovery.isEnabled()).isFalse();
    }

    @Test
    void crashAfterDebit_beforeCredit_recoveryCompensatesAndRestoresInvariants() {
        TransferRequest req = new TransferRequest("v2-crash-debit", Bank.ALPHA, 1, Bank.BETA, 2, AMOUNT_150);
        long transferId = alpha.debitAndRecordPending(req);

        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("850.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertThat(invariants.check().isConsistent()).isFalse();

        int resolved = recovery.recover(Duration.ZERO);

        assertThat(resolved).isEqualTo(1);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        TransferRecord row = alpha.findTransfer(transferId).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(row.finalizedAt()).isNotNull();
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void crashAfterCredit_beforeMarkCompleted_recoveryFinalizesWithoutDoubleCredit() {
        TransferRequest req = new TransferRequest("v2-crash-credit", Bank.ALPHA, 1, Bank.BETA, 2, AMOUNT_150);
        long transferId = alpha.debitAndRecordPending(req);
        beta.creditOnce(req);

        assertThat(alpha.findTransfer(transferId).orElseThrow().status()).isEqualTo(TransferStatus.PENDING);

        int resolved = recovery.recover(Duration.ZERO);

        assertThat(resolved).isEqualTo(1);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("850.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1150.00");
        TransferRecord row = alpha.findTransfer(transferId).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(row.finalizedAt()).isNotNull();
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void crashBetaToAlpha_recoveryCompensatesSourceBank() {
        TransferRequest req = new TransferRequest("v2-crash-b2a", Bank.BETA, 5, Bank.ALPHA, 6, AMOUNT_150);
        long transferId = beta.debitAndRecordPending(req);

        int resolved = recovery.recover(Duration.ZERO);

        assertThat(resolved).isEqualTo(1);
        assertThat(beta.balanceOf(5)).isEqualByComparingTo("1000.00");
        assertThat(alpha.balanceOf(6)).isEqualByComparingTo("1000.00");
        assertThat(beta.findTransfer(transferId).orElseThrow().status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void exhaustedCompensationDuringTransfer_isReconciledByOrchestratorRecovery() {
        FaultInjector persistentComp = point -> {
            if (point == FaultPoint.AFTER_DEBIT || point == FaultPoint.DURING_COMPENSATION) {
                throw new BankUnavailableException("Persistent compensation error");
            }
        };
        OrchestratedTransferService service = new OrchestratedTransferService(
                banks, persistentComp, req -> FraudDecision.APPROVED, (id, outcome) -> {}, 3, 10L);
        TransferRequest req = new TransferRequest("v2-comp-recover", Bank.ALPHA, 1, Bank.BETA, 2, AMOUNT_150);

        TransferResult result = service.transfer(req);

        assertThat(result.outcome()).isEqualTo(TransferOutcome.FAILED_TECHNICAL);
        assertThat(result.status()).isEqualTo(TransferStatus.PENDING);

        int resolved = recovery.recover(Duration.ZERO);

        assertThat(resolved).isEqualTo(1);
        assertThat(alpha.balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(beta.balanceOf(2)).isEqualByComparingTo("1000.00");
        assertThat(alpha.findTransfer(result.transferId()).orElseThrow().status())
                .isEqualTo(TransferStatus.COMPENSATED);
        assertThat(invariants.check().isConsistent()).isTrue();
    }
}
