package ro.saga.transfer.orchestration;

import org.junit.jupiter.api.Test;
import ro.saga.transfer.bank.InsufficientFundsException;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.BankUnavailableException;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferStatus;
import ro.saga.transfer.orchestration.state.AwaitingRecovery;
import ro.saga.transfer.orchestration.state.Compensated;
import ro.saga.transfer.orchestration.state.Compensating;
import ro.saga.transfer.orchestration.state.Completed;
import ro.saga.transfer.orchestration.state.Credited;
import ro.saga.transfer.orchestration.state.Debited;
import ro.saga.transfer.orchestration.state.Failed;
import ro.saga.transfer.orchestration.state.FraudApproved;
import ro.saga.transfer.orchestration.state.Started;
import ro.saga.transfer.orchestration.state.TransferState;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransferStateTest {

    private static SagaContext context() {
        TransferRequest req = new TransferRequest("state-test", Bank.ALPHA, 1, Bank.BETA, 2, new BigDecimal("50.00"));
        return new SagaContext(req, null, null);
    }

    @Test
    void terminalStates_cannotAdvanceAndThrowIllegalState() {
        SagaContext ctx = context();
        List<TransferState> terminals = List.of(
                Completed.INSTANCE, Compensated.INSTANCE, AwaitingRecovery.INSTANCE, Failed.INSTANCE);

        for (TransferState terminal : terminals) {
            assertThat(terminal.isTerminal()).isTrue();
            assertThatThrownBy(() -> terminal.advance(ctx, null))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void nonTerminalStates_cannotProduceTransferResultDirectly() {
        SagaContext ctx = context();
        List<TransferState> nonTerminals = List.of(
                Started.INSTANCE, Debited.INSTANCE, FraudApproved.INSTANCE, Credited.INSTANCE, Compensating.INSTANCE);

        for (TransferState state : nonTerminals) {
            assertThat(state.isTerminal()).isFalse();
            assertThatThrownBy(() -> state.toResult(ctx))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void started_onInsufficientFunds_transitionsToFailedWithRejectedOutcome() {
        SagaContext ctx = context();

        TransferState next = Started.INSTANCE.onFailure(ctx, new InsufficientFundsException(1, new BigDecimal("50.00")));

        assertThat(next).isSameAs(Failed.INSTANCE);
        TransferResult result = next.toResult(ctx);
        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_INSUFFICIENT_FUNDS);
        assertThat(result.status()).isEqualTo(TransferStatus.FAILED);
        assertThat(result.transferId()).isNull();
    }

    @Test
    void started_onTechnicalError_transitionsToFailedBeforeDebit() {
        SagaContext ctx = context();

        TransferState next = Started.INSTANCE.onFailure(ctx, new BankUnavailableException("Alpha Bank down"));

        assertThat(next).isSameAs(Failed.INSTANCE);
        TransferResult result = next.toResult(ctx);
        assertThat(result.outcome()).isEqualTo(TransferOutcome.FAILED_TECHNICAL);
        assertThat(result.status()).isEqualTo(TransferStatus.FAILED);
        assertThat(result.message()).contains("Alpha Bank down");
    }

    @Test
    void debited_onFraudRejection_transitionsToCompensatingAndMapsToRejectedFraud() {
        SagaContext ctx = context();
        ctx.transferId(7L);

        TransferState next = Debited.INSTANCE.onFailure(ctx, new FraudRejectedException("state-test"));

        assertThat(next).isSameAs(Compensating.INSTANCE);
        TransferResult result = Compensated.INSTANCE.toResult(ctx);
        assertThat(result.outcome()).isEqualTo(TransferOutcome.REJECTED_FRAUD);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(result.transferId()).isEqualTo(7L);
    }

    @Test
    void debited_onTechnicalError_transitionsToCompensatingAndMapsToCompensated() {
        SagaContext ctx = context();
        ctx.transferId(9L);

        TransferState next = Debited.INSTANCE.onFailure(ctx, new BankUnavailableException("Fraud timeout"));

        assertThat(next).isSameAs(Compensating.INSTANCE);
        TransferResult result = Compensated.INSTANCE.toResult(ctx);
        assertThat(result.outcome()).isEqualTo(TransferOutcome.COMPENSATED);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPENSATED);
        assertThat(result.transferId()).isEqualTo(9L);
    }

    @Test
    void credited_onFailure_neverCompensatesAndTransitionsToAwaitingRecovery() {
        SagaContext ctx = context();
        ctx.transferId(11L);

        TransferState next = Credited.INSTANCE.onFailure(ctx, new BankUnavailableException("Alpha Bank unreachable"));

        assertThat(next).isSameAs(AwaitingRecovery.INSTANCE);
        TransferResult result = next.toResult(ctx);
        assertThat(result.outcome()).isEqualTo(TransferOutcome.FAILED_TECHNICAL);
        assertThat(result.status()).isEqualTo(TransferStatus.PENDING);
        assertThat(result.transferId()).isEqualTo(11L);
    }
}
