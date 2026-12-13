package ro.saga.transfer.choreography;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rule 6 holds for V3 only with one caller: the faults are drawn on the bus threads, which under concurrency serve
 * the transfers of all callers in an order that changes between runs (see docs/adr/ADR-003-v3-choreographed-saga.md).
 */
@TestPropertySource(properties = "app.recovery.enabled=false")
class V3ReproducibilityTest extends AbstractBankIntegrationTest {

    private static final int SERIAL_CALLER = 1;
    private static final int TRANSFERS = 1000;
    private static final double FAULT_RATE = 0.1;
    private static final long SEED = 42;

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Test
    void sameSeedSerially_givesTheSameResultForEveryTransfer() {
        Map<String, TransferResult> first = runOnCleanDatabases();
        Map<String, TransferResult> second = runOnCleanDatabases();

        assertThat(first).hasSize(TRANSFERS);
        assertThat(first.values()).anyMatch(result -> result.outcome() == TransferOutcome.COMPENSATED);
        assertThat(second).containsExactlyEntriesOf(first);
    }

    private Map<String, TransferResult> runOnCleanDatabases() {
        ledger.resetData();
        List<TransferRequest> requests =
                SimulatedChoreography.workload(SEED, SERIAL_CALLER, TRANSFERS, "v3-reproducibility").getFirst();
        Map<String, TransferResult> results = new LinkedHashMap<>();
        try (TransferEventBus bus = SimulatedChoreography.newBus()) {
            ChoreographedTransferService service = SimulatedChoreography.start(bus, banks, SEED, FAULT_RATE);
            requests.forEach(request -> results.put(request.idempotencyKey(), service.transfer(request)));
        }
        return results;
    }
}
