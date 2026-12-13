package ro.saga.transfer.benchmark;

import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The recovery mechanism of every variant, as configured at startup (docs/contracts.md, "Recuperarea").
 * <p>
 * Each variant reads its {@code enabled} flag once, at startup, and all variants share the {@code transfer} rows.
 * So a benchmark JVM can measure only variants whose recovery is the one switched on: two jobs would finalize the
 * same rows, and a variant measured without its own recovery would never become quiet. scripts/run-m2.sh starts
 * one JVM per variant with the right flags; {@link #requireConsistent} refuses anything else.
 */
public final class RecoverySettings {

    /** The flag prefix of each variant's recovery, as in the contract suite's {@code recoveryFlag()}. */
    static final Map<String, String> PREFIXES = Map.of(
            "V1", "app.recovery",
            "V2", "app.orchestration.recovery",
            "V3", "app.choreography.replay",
            "V4", "app.twophase.recovery");

    /** One variant's recovery: whether it runs, how old a PENDING row must be, and how often it looks. */
    public record Recovery(String variant, String flag, boolean enabled, long staleAfterMs, long intervalMs) {

        /** Two passes over every stale row: the bound used for V1 since M1, now per variant. */
        public Duration quiescenceBound() {
            return QuiescenceAwaiter.recoveryBound(enabled, staleAfterMs, intervalMs);
        }
    }

    private final Map<String, Recovery> byVariant;

    RecoverySettings(Map<String, Recovery> byVariant) {
        this.byVariant = Map.copyOf(byVariant);
    }

    public static RecoverySettings from(Environment environment) {
        Map<String, Recovery> byVariant = new LinkedHashMap<>();
        PREFIXES.forEach((variant, prefix) -> byVariant.put(variant, new Recovery(
                variant,
                prefix + ".enabled",
                // Only V1 recovers by default (application.yml); the others are switched on explicitly.
                environment.getProperty(prefix + ".enabled", Boolean.class, "V1".equals(variant)),
                environment.getProperty(prefix + ".stale-after-ms", Long.class, 5000L),
                environment.getProperty(prefix + ".interval-ms", Long.class, 1000L))));
        return new RecoverySettings(byVariant);
    }

    /** Empty for a variant without a known recovery (a test stub, for example). */
    public Optional<Recovery> of(String variant) {
        return Optional.ofNullable(byVariant.get(variant));
    }

    public List<Recovery> enabled() {
        return byVariant.values().stream()
                .filter(Recovery::enabled)
                .sorted(Comparator.comparing(Recovery::variant))
                .toList();
    }

    /**
     * Fails when the switched-on recovery does not belong to the measured variants: another variant's job would
     * finalize their rows, or a measured variant would be left without recovery while another one has it.
     * A run with no recovery at all is allowed (the M1 tests do it); it simply waits zero for quiet.
     */
    public void requireConsistent(List<String> measuredVariants) {
        List<Recovery> enabled = enabled();
        List<String> problems = new ArrayList<>();
        if (enabled.size() > 1) {
            problems.add("more than one recovery is switched on: "
                    + enabled.stream().map(Recovery::flag).toList());
        }
        for (Recovery recovery : enabled) {
            if (!measuredVariants.contains(recovery.variant())) {
                problems.add(recovery.flag() + "=true, but " + recovery.variant() + " is not measured");
            }
        }
        if (!enabled.isEmpty()) {
            for (String variant : measuredVariants) {
                of(variant).filter(recovery -> !recovery.enabled()).ifPresent(recovery ->
                        problems.add(variant + " is measured without its recovery (" + recovery.flag() + "=false)"));
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Recovery flags do not match app.benchmark.variants " + measuredVariants
                    + ": " + String.join("; ", problems) + ". Measure one variant per JVM with only its flag on "
                    + "(scripts/run-m2.sh does this).");
        }
    }
}
