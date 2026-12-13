package ro.saga.transfer.benchmark;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import ro.saga.transfer.bank.InvariantChecker;
import ro.saga.transfer.bank.InvariantReport;
import ro.saga.transfer.bank.LedgerService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Scenario {@code crash}, second half ({@code app.benchmark.mode=recovery-only}): the JVM that ran the load was
 * killed with {@code kill -9}; this one starts on the same databases, does not reset them, and measures how long the
 * measured variant's own recovery takes to bring them back to rules I1-I3. One row per check in
 * {@code recovery.csv}, the money-in-flight samples in {@code raw/<run_id>-inflight.csv}.
 */
@Component
@Profile("benchmark")
public class RecoveryCheck {

    public static final String RESULTS_FILE = "recovery.csv";
    public static final List<String> HEADER = List.of(
            "run_id", "git_sha", "timestamp", "variant", "scenario",
            "pending_at_start", "inflight_money_at_start", "money_missing_at_start",
            "time_to_consistency_ms", "pending_left", "money_lost", "negative_balances");

    /** One check: what the crash left behind and how long recovery took; time is empty when it never got there. */
    public record Result(String runId, Instant timestamp, String variant, long pendingAtStart,
                         BigDecimal inFlightAtStart, BigDecimal missingAtStart, Long timeToConsistencyMs,
                         InvariantReport invariants) {

        public boolean passedGate() {
            return invariants.isConsistent();
        }
    }

    private static final Logger log = LoggerFactory.getLogger(RecoveryCheck.class);
    private static final Duration MINIMUM_WAIT = Duration.ofSeconds(30);

    private final LedgerService ledger;
    private final InvariantChecker invariantChecker;
    private final BenchmarkProperties properties;
    private final Environment environment;
    private final Path directory;

    @Autowired
    public RecoveryCheck(LedgerService ledger, InvariantChecker invariantChecker, BenchmarkProperties properties,
                         Environment environment) {
        this(ledger, invariantChecker, properties, environment, Path.of(properties.outputDir()));
    }

    RecoveryCheck(LedgerService ledger, InvariantChecker invariantChecker, BenchmarkProperties properties,
                  Environment environment, Path directory) {
        this.ledger = ledger;
        this.invariantChecker = invariantChecker;
        this.properties = properties;
        this.environment = environment;
        this.directory = directory;
    }

    /**
     * Rows left by the crash become stale only after the variant's stale-after time, and the JVM starts late, so
     * the wait is the variant's bound but at least {@link #MINIMUM_WAIT}; an explicit quiescence timeout wins.
     */
    static Duration boundFor(BenchmarkProperties properties, Environment environment) {
        long explicit = environment.getProperty("app.benchmark.quiescence-timeout-ms", Long.class, -1L);
        if (explicit >= 0) {
            return Duration.ofMillis(explicit);
        }
        RecoverySettings recovery = RecoverySettings.from(environment);
        recovery.requireConsistent(properties.variants());
        Duration variantBound = recovery.of(single(properties)).map(RecoverySettings.Recovery::quiescenceBound)
                .orElse(Duration.ZERO);
        return variantBound.compareTo(MINIMUM_WAIT) > 0 ? variantBound : MINIMUM_WAIT;
    }

    private static String single(BenchmarkProperties properties) {
        if (properties.variants().size() != 1) {
            throw new IllegalArgumentException("app.benchmark.mode=recovery-only checks one variant, got "
                    + properties.variants());
        }
        return properties.variants().getFirst();
    }

    public Result run() {
        String variant = single(properties);
        Duration bound = boundFor(properties, environment);
        String runId = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
                + "-" + variant + "-" + properties.scenario() + "-recovery";
        Instant timestamp = Instant.now();
        long pendingAtStart = ledger.countPendingTransfers();
        BigDecimal inFlightAtStart = ledger.getInFlightMoney();
        BigDecimal missingAtStart = LedgerService.EXPECTED_TOTAL.subtract(ledger.getTotalMoney());
        log.info("{}: crash left {} unfinished transfers, {} lei in flight, {} lei missing; waiting up to {}",
                runId, pendingAtStart, inFlightAtStart, missingAtStart, bound);

        InFlightSampler sampler = new InFlightSampler(ledger::getTotalMoney, ledger::getInFlightMoney,
                Duration.ofMillis(properties.sampleIntervalMs()));
        long begin = System.nanoTime();
        sampler.start();
        long left;
        List<InFlightSampler.Sample> samples;
        try {
            left = new QuiescenceAwaiter(ledger::countPendingTransfers, bound, Duration.ofMillis(100)).await();
        } finally {
            samples = sampler.stop();
        }
        Long elapsed = left == 0 ? (System.nanoTime() - begin) / 1_000_000 : null;
        Result result = new Result(runId, timestamp, variant, pendingAtStart, inFlightAtStart, missingAtStart,
                elapsed, invariantChecker.check());
        new RawDataWriter(directory.resolve(BenchmarkOutput.RAW_DIRECTORY)).writeInFlight(runId, samples);
        append(result);
        log.info("{}: consistent after {} ms, money_lost={}, pending_left={} {}", runId, elapsed,
                result.invariants().moneyLost().toPlainString(), result.invariants().pendingTransfers(),
                result.passedGate() ? "OK" : "GATE FAILED");
        return result;
    }

    private void append(Result r) {
        Path file = directory.resolve(RESULTS_FILE);
        String row = String.join(",", r.runId(), properties.gitSha(), r.timestamp().toString(), r.variant(),
                properties.scenario(), Long.toString(r.pendingAtStart()), r.inFlightAtStart().toPlainString(),
                r.missingAtStart().toPlainString(),
                r.timeToConsistencyMs() == null ? "" : String.format(Locale.ROOT, "%d", r.timeToConsistencyMs()),
                Long.toString(r.invariants().pendingTransfers()), r.invariants().moneyLost().toPlainString(),
                Long.toString(r.invariants().negativeBalances()));
        try {
            Files.createDirectories(directory);
            boolean header = !Files.exists(file) || Files.size(file) == 0;
            Files.writeString(file, (header ? String.join(",", HEADER) + "\n" : "") + row + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
    }
}
