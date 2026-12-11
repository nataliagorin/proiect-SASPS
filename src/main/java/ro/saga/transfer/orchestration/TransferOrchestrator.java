package ro.saga.transfer.orchestration;

import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.TransferRequest;

import java.util.List;

/**
 * Runs the steps of a transfer in order.
 */
public class TransferOrchestrator {

    private final Banks banks;
    private final List<TransferStep> steps;
    private final FaultInjector faults;

    public TransferOrchestrator(Banks banks, List<TransferStep> steps, FaultInjector faults) {
        this.banks = banks;
        this.steps = List.copyOf(steps);
        this.faults = faults;
    }

    public SagaContext run(TransferRequest request) {
        SagaContext context = new SagaContext(request, banks.of(request.fromBank()), banks.of(request.toBank()));
        for (TransferStep step : steps) {
            step.execute(context);
            step.faultAfter().ifPresent(faults::maybeFail);
        }
        return context;
    }
}
