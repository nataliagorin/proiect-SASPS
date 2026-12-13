package ro.saga.transfer.benchmark;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.TransferRequest;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The second half of the crash scenario: a debit left PENDING by a "killed" JVM, then V1's own recovery. */
@TestPropertySource(properties = {"app.recovery.enabled=true", "app.recovery.stale-after-ms=1000",
        "app.recovery.interval-ms=200"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RecoveryCheckIntegrationTest extends AbstractBankIntegrationTest {

    @TempDir
    Path output;

    @Autowired
    private Banks banks;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    @Autowired
    private Environment environment;

    @AfterEach
    void reset() {
        ledger.resetData();
    }

    @Test
    void measuresHowLongTheVariantsRecoveryTakesAfterACrash() throws IOException {
        ledger.resetData();
        // What kill -9 right after the debit leaves behind: the money is out of Alpha and nowhere else.
        banks.of(Bank.ALPHA).debitAndRecordPending(
                new TransferRequest("crash-1", Bank.ALPHA, 1, Bank.BETA, 2, new BigDecimal("25.00")));
        TestProperties properties = new TestProperties();
        properties.scenario = "crash";

        RecoveryCheck.Result result = new RecoveryCheck(ledger, invariants, properties.build(), environment, output).run();

        assertThat(result.pendingAtStart()).isEqualTo(1);
        assertThat(result.missingAtStart()).isEqualByComparingTo("25.00");
        assertThat(result.inFlightAtStart()).isEqualByComparingTo("25.00");
        assertThat(result.timeToConsistencyMs()).isNotNull().isBetween(500L, 20_000L);
        assertThat(result.passedGate()).isTrue();
        List<String> lines = Files.readAllLines(output.resolve(RecoveryCheck.RESULTS_FILE));
        assertThat(lines.getFirst()).isEqualTo(String.join(",", RecoveryCheck.HEADER));
        assertThat(lines.get(1).split(",", -1)).hasSize(RecoveryCheck.HEADER.size());
        assertThat(lines.get(1)).contains(",V1,crash,1,25.00,25.00,");
        assertThat(output.resolve("raw").resolve(result.runId() + "-inflight.csv")).exists();
    }
}
