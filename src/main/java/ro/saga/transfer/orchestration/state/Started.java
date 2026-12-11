package ro.saga.transfer.orchestration.state;

import ro.saga.transfer.bank.AccountNotFoundException;
import ro.saga.transfer.bank.DuplicateTransferException;
import ro.saga.transfer.bank.InsufficientFundsException;
import ro.saga.transfer.orchestration.SagaContext;
import ro.saga.transfer.orchestration.TransferOrchestrator;
import ro.saga.transfer.orchestration.TransferStep;

/**
 * Initial state: executes the debit step on the source bank.
 */
public final class Started implements TransferState {

    public static final Started INSTANCE = new Started();

    private Started() {
    }

    @Override
    public String name() {
        return "Started";
    }

    @Override
    public TransferState advance(SagaContext context, TransferOrchestrator orchestrator) {
        TransferStep debit = orchestrator.debitStep();
        try {
            debit.execute(context);
            context.recordExecuted(debit);
        } catch (DuplicateTransferException e) {
            return orchestrator.resolveDuplicate(context);
        } catch (AccountNotFoundException e) {
            throw e;
        } catch (RuntimeException e) {
            return onFailure(context, e);
        }

        try {
            debit.faultAfter().ifPresent(orchestrator.faults()::maybeFail);
        } catch (RuntimeException e) {
            return Debited.INSTANCE.onFailure(context, e);
        }
        return Debited.INSTANCE;
    }

    @Override
    public TransferState onFailure(SagaContext context, Throwable cause) {
        if (cause instanceof InsufficientFundsException) {
            context.markInsufficientFunds();
            return Failed.INSTANCE;
        }
        context.failureReason(TransferState.reasonOf(cause));
        return Failed.INSTANCE;
    }
}
