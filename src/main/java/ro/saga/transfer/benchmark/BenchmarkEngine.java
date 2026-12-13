package ro.saga.transfer.benchmark;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.InvariantReport;
import ro.saga.transfer.bank.LedgerService;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferService;
import ro.saga.transfer.fault.FaultProperties;
import ro.saga.transfer.fault.SimulatedFaultInjector;
import ro.saga.transfer.fraud.FraudProperties;
import ro.saga.transfer.fraud.SimulatedFraudCheckService;
import ro.saga.transfer.twophase.LockHoldRecorder;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@Profile("benchmark")
public class BenchmarkEngine {

    private static final Logger log = LoggerFactory.getLogger(BenchmarkEngine.class);
    private static final Duration QUIESCENCE_POLL = Duration.ofMillis(100);

    private Map<String, TransferService> variants;
    private LedgerService ledger;
    private InvariantChecker invariantChecker;
    private SimulatedFaultInjector faults;
    private SimulatedFraudCheckService fraud;
    private BenchmarkProperties properties;
    private WorkloadGenerator workload;
    private final LoadExecutor executor = new LoadExecutor();
    private final Duration quiescenceBound;
    private final Map<String, Duration> quiescenceBounds;
    private Set<FaultPoint> faultPoints;
    private FraudProperties fraudProperties;
    private LockHoldRecorder lockHolds;
    private ChaosController chaos;

    /**
     * Spring: the quiescence bound of each variant follows that variant's own recovery settings, and the
     * recovery flags must match the measured variants ({@link RecoverySettings#requireConsistent}).
     */
    @Autowired
    public BenchmarkEngine(
            Map<String, TransferService> variants,
            LedgerService ledger,
            InvariantChecker invariantChecker,
            SimulatedFaultInjector faults,
            SimulatedFraudCheckService fraud,
            BenchmarkProperties properties,
            LockHoldRecorder lockHolds,
            Environment environment) {
        this(variants, ledger, invariantChecker, faults, fraud, properties, lockHolds,
                RecoverySettings.from(environment),
                environment.getProperty("app.benchmark.quiescence-timeout-ms", Long.class, -1L));
    }

    BenchmarkEngine(
            Map<String, TransferService> variants,
            LedgerService ledger,
            InvariantChecker invariantChecker,
            SimulatedFaultInjector faults,
            SimulatedFraudCheckService fraud,
            BenchmarkProperties properties,
            LockHoldRecorder lockHolds,
            RecoverySettings recovery,
            long quiescenceTimeoutMs) {
        this(variants, ledger, invariantChecker, faults, fraud, properties, lockHolds,
                boundsFor(properties.variants(), recovery, quiescenceTimeoutMs));
        recovery.requireConsistent(properties.variants());
        quiescenceBounds.forEach((variant, bound) -> log.info("{}: waits at most {} for quiescence", variant, bound));
    }

    /** Tests and M1 callers: one bound for every variant, from the V1 recovery settings. */
    public BenchmarkEngine(
            Map<String, TransferService> variants,
            LedgerService ledger,
            InvariantChecker invariantChecker,
            SimulatedFaultInjector faults,
            SimulatedFraudCheckService fraud,
            BenchmarkProperties properties,
            LockHoldRecorder lockHolds,
            @Value("${app.recovery.enabled:true}") boolean recoveryEnabled,
            @Value("${app.recovery.stale-after-ms:5000}") long staleAfterMs,
            @Value("${app.recovery.interval-ms:1000}") long recoveryIntervalMs,
            @Value("${app.benchmark.quiescence-timeout-ms:-1}") long quiescenceTimeoutMs) {
        initialize(variants, ledger, invariantChecker, faults, fraud, properties, lockHolds);
        // Each variant recovers differently; without an explicit timeout the bound follows the V1 RecoveryJob.
        this.quiescenceBound = quiescenceTimeoutMs >= 0
                ? Duration.ofMillis(quiescenceTimeoutMs)
                : QuiescenceAwaiter.recoveryBound(recoveryEnabled, staleAfterMs, recoveryIntervalMs);
        this.quiescenceBounds = Map.of();
    }

    private BenchmarkEngine(
            Map<String, TransferService> variants,
            LedgerService ledger,
            InvariantChecker invariantChecker,
            SimulatedFaultInjector faults,
            SimulatedFraudCheckService fraud,
            BenchmarkProperties properties,
            LockHoldRecorder lockHolds,
            Map<String, Duration> quiescenceBounds) {
        initialize(variants, ledger, invariantChecker, faults, fraud, properties, lockHolds);
        this.quiescenceBound = Duration.ZERO;
        this.quiescenceBounds = Map.copyOf(quiescenceBounds);
    }

    private static Map<String, Duration> boundsFor(
            List<String> measured, RecoverySettings recovery, long quiescenceTimeoutMs) {
        Map<String, Duration> bounds = new HashMap<>();
        for (String variant : measured) {
            bounds.put(variant, quiescenceTimeoutMs >= 0
                    ? Duration.ofMillis(quiescenceTimeoutMs)
                    : recovery.of(variant).map(RecoverySettings.Recovery::quiescenceBound).orElse(Duration.ZERO));
        }
        return bounds;
    }

    /** Network faults of the outage and latency scenarios; none unless the benchmark profile provides them. */
    @Autowired(required = false)
    public void setChaos(ChaosController chaos) {
        this.chaos = chaos;
    }

    /** The longest the engine waits for no PENDING row after a run of {@code variant}. */
    public Duration quiescenceBound(String variant) {
        return quiescenceBounds.getOrDefault(variant, quiescenceBound);
    }

    private void initialize(
            Map<String, TransferService> variants,
            LedgerService ledger,
            InvariantChecker invariantChecker,
            SimulatedFaultInjector faults,
            SimulatedFraudCheckService fraud,
            BenchmarkProperties properties,
            LockHoldRecorder lockHolds) {
        for (String variant : properties.variants()) {
            if (!variants.containsKey(variant)) {
                throw new IllegalArgumentException(
                        "app.benchmark.variants: no TransferService bean named " + variant + "; available: "
                                + variants.keySet());
            }
        }
        this.variants = Map.copyOf(variants);
        this.ledger = ledger;
        this.invariantChecker = invariantChecker;
        this.faults = faults;
        this.fraud = fraud;
        this.properties = properties;
        this.workload = new WorkloadGenerator(properties);
        this.lockHolds = lockHolds;
        // The points and the fraud rule come from app.fault.points and app.fraud.*; only the rate varies.
        this.faultPoints = faults.properties().points();
        this.fraudProperties = fraud.properties();
    }

    public RunMeasurement execute(RunConfig config, String runId) {
        TransferService service = variants.get(config.variant());
        Duration bound = quiescenceBound(config.variant());
        QuiescenceAwaiter quiescence = new QuiescenceAwaiter(ledger::countPendingTransfers, bound, QUIESCENCE_POLL);

        if (properties.warmupTransfers() > 0) {
            configureFaults(config);
            ledger.resetData();
            executor.run(service, workload.generate(~config.seed(), config.repetition(), config.threads(),
                    properties.warmupTransfers(), "warmup-" + runId));
            long left = quiescence.await();
            if (left > 0) {
                log.warn("{}: {} warmup transfers still PENDING after {}", runId, left, bound);
            }
        }

        ledger.resetData();
        lockHolds.drainMillis();
        // A new FaultProperties object restarts every thread's fault sequence, so the run is reproducible.
        configureFaults(config);
        List<List<TransferRequest>> transfers = workload.generate(config.seed(), config.repetition(),
                config.threads(), properties.transfers(), runId);
        BigDecimal moneyBefore = ledger.getTotalMoney();
        InFlightSampler sampler = new InFlightSampler(ledger::getTotalMoney, ledger::getInFlightMoney,
                Duration.ofMillis(properties.sampleIntervalMs()));

        Instant startedAt = Instant.now();
        if (chaos != null) {
            chaos.beforeLoad(runId);
        }
        sampler.start();
        LoadExecutor.LoadResult load;
        long pendingLeft;
        List<InFlightSampler.Sample> samples;
        try {
            load = executor.run(service, transfers);
            if (chaos != null) {
                chaos.awaitOutageEnd();
            }
            pendingLeft = quiescence.await();
        } finally {
            // Sampling continues through quiescence, so G4 and G7 show how the leftovers are resolved.
            samples = sampler.stop();
            if (chaos != null) {
                chaos.afterRun(runId);
            }
        }
        InvariantReport report = invariantChecker.check();
        List<Double> windows = ledger.inconsistencyWindowsMillis();
        return new RunMeasurement(config, runId, startedAt, load, samples, moneyBefore, report, windows,
                lockHolds.drainMillis(), pendingLeft);
    }

    private void configureFaults(RunConfig config) {
        faults.reconfigure(new FaultProperties(config.faultSeed(), config.failureRate(), faultPoints));
        fraud.reconfigure(new FraudProperties(fraudProperties.latencyMs(), fraudProperties.maxAmount(),
                fraudProperties.blockedAccounts()));
    }
}
