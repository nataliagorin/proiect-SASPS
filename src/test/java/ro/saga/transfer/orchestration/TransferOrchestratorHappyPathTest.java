package ro.saga.transfer.orchestration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FraudDecision;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferStatus;
import ro.saga.transfer.orchestration.steps.AuditStep;
import ro.saga.transfer.orchestration.steps.CompleteStep;
import ro.saga.transfer.orchestration.steps.CreditStep;
import ro.saga.transfer.orchestration.steps.DebitStep;
import ro.saga.transfer.orchestration.steps.FraudCheckStep;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "app.recovery.enabled=false")
class TransferOrchestratorHappyPathTest extends AbstractBankIntegrationTest {

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    private final AtomicInteger audited = new AtomicInteger();

    @BeforeEach
    void resetData() {
        ledger.resetData();
        audited.set(0);
    }

    private TransferOrchestrator orchestrator() {
        List<TransferStep> steps = List.of(
                new DebitStep(),
                new FraudCheckStep(request -> FraudDecision.APPROVED),
                new CreditStep(),
                new CompleteStep(),
                new AuditStep((id, outcome) -> audited.incrementAndGet()));
        return new TransferOrchestrator(banks, steps, FaultInjector.NONE);
    }

    @Test
    void alphaToBeta_movesMoneyAndCompletesTheSourceRow() {
        TransferRequest request = new TransferRequest("v2-a2b", Bank.ALPHA, 1, Bank.BETA, 2, new BigDecimal("100.00"));

        SagaContext context = orchestrator().run(request);

        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("900.00");
        assertThat(banks.of(Bank.BETA).balanceOf(2)).isEqualByComparingTo("1100.00");
        TransferRecord row = banks.of(Bank.ALPHA).findTransfer(context.transferId()).orElseThrow();
        assertThat(row.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(row.finalizedAt()).isNotNull();
        assertThat(audited).hasValue(1);
        assertThat(invariants.check().isConsistent()).isTrue();
    }

    @Test
    void betaToAlpha_movesMoneyAndCompletesTheSourceRow() {
        TransferRequest request = new TransferRequest("v2-b2a", Bank.BETA, 3, Bank.ALPHA, 4, new BigDecimal("250.50"));

        SagaContext context = orchestrator().run(request);

        assertThat(banks.of(Bank.BETA).balanceOf(3)).isEqualByComparingTo("749.50");
        assertThat(banks.of(Bank.ALPHA).balanceOf(4)).isEqualByComparingTo("1250.50");
        assertThat(banks.of(Bank.BETA).findTransfer(context.transferId()).orElseThrow().status())
                .isEqualTo(TransferStatus.COMPLETED);
        assertThat(invariants.check().isConsistent()).isTrue();
    }
}
