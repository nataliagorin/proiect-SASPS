package ro.saga.transfer.benchmark;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.AbstractBankIntegrationTest;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferService;
import ro.saga.transfer.fault.FaultProperties;
import ro.saga.transfer.fault.SimulatedFaultInjector;
import ro.saga.transfer.fraud.SimulatedFraudCheckService;
import ro.saga.transfer.twophase.LockHoldRecorder;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The benchmark on each M2 variant, with only that variant's recovery switched on, as scripts/run-m2.sh runs it.
 * A short recovery period keeps the quiescence wait short; each context is closed afterwards so its recovery job
 * cannot touch the rows of later tests.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class VariantBenchmarkIntegrationTest extends AbstractBankIntegrationTest {

    @Autowired
    private Map<String, TransferService> variants;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private InvariantChecker invariants;

    @Autowired
    private SimulatedFaultInjector faults;

    @Autowired
    private SimulatedFraudCheckService fraud;

    @Autowired
    private LockHoldRecorder lockHolds;

    @Autowired
    private Environment environment;

    abstract String variant();

    @AfterEach
    void restore() {
        faults.reconfigure(new FaultProperties(42, 0, null));
        ledger.resetData();
    }

    @Test
    void runWithFailuresPassesTheGateUsingTheVariantsOwnRecovery() {
        TestProperties properties = new TestProperties();
        properties.variants = List.of(variant());
        properties.transfers = 300;
        properties.warmupTransfers = 20;
        BenchmarkEngine engine = new BenchmarkEngine(variants, ledger, invariants, faults, fraud, properties.build(),
                lockHolds, environment);

        RunMeasurement measurement = engine.execute(new RunConfig(variant(), "baseline", 0.2, 4, 1, 42, 20), "it-" + variant());

        assertThat(engine.quiescenceBound(variant())).isEqualTo(Duration.ofMillis(2 * 1000 + 200));
        assertThat(measurement.load().transfers()).isEqualTo(300);
        assertThat(measurement.load().exceptions()).isZero();
        assertThat(measurement.load().count(TransferOutcome.COMPLETED)).isPositive();
        assertThat(measurement.invariants().moneyLost()).isEqualByComparingTo("0");
        assertThat(measurement.pendingLeft()).isZero();
        assertThat(measurement.passedGate()).isTrue();
        checkVariantSpecifics(measurement);
    }

    void checkVariantSpecifics(RunMeasurement measurement) {
        assertThat(measurement.load().count(TransferOutcome.COMPENSATED)).isPositive();
        assertThat(measurement.lockHoldsMs()).isEmpty();
    }
}

@TestPropertySource(properties = {"app.orchestration.recovery.enabled=true",
        "app.orchestration.recovery.stale-after-ms=1000", "app.orchestration.recovery.interval-ms=200"})
class V2BenchmarkIntegrationTest extends VariantBenchmarkIntegrationTest {

    @Override
    String variant() {
        return "V2";
    }
}

@TestPropertySource(properties = {"app.choreography.replay.enabled=true", "app.choreography.result-timeout-ms=500",
        "app.choreography.replay.stale-after-ms=1000", "app.choreography.replay.interval-ms=200"})
class V3BenchmarkIntegrationTest extends VariantBenchmarkIntegrationTest {

    @Override
    String variant() {
        return "V3";
    }
}

@TestPropertySource(properties = {"app.twophase.recovery.enabled=true",
        "app.twophase.recovery.stale-after-ms=1000", "app.twophase.recovery.interval-ms=200"})
class V4BenchmarkIntegrationTest extends VariantBenchmarkIntegrationTest {

    @Override
    String variant() {
        return "V4";
    }

    // Two-phase commit never compensates: a failure before COMMIT PREPARED rolls both banks back.
    @Override
    void checkVariantSpecifics(RunMeasurement measurement) {
        assertThat(measurement.lockHoldsMs()).isNotEmpty().allSatisfy(ms -> assertThat(ms).isNotNegative());
    }
}
