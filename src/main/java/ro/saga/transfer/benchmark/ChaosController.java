package ro.saga.transfer.benchmark;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Network faults for the M2 scenarios, through Toxiproxy (docker-compose.chaos.yml, profile {@code chaos}):
 * <ul>
 *   <li>{@code latency}: a fixed delay on every response of one bank, for the whole measured run;</li>
 *   <li>{@code outage}: one bank cut off {@code outage-start-ms} after the load starts, for {@code outage-duration-ms}.</li>
 * </ul>
 * Settings are {@code app.benchmark.chaos.*}; with none set nothing happens and Toxiproxy is never called.
 * The proxies are reset before and after every run, so a failed run never leaves a bank cut off. Outage events
 * go to {@code raw/<run_id>-events.csv} for the recovery timeline (G7).
 */
@Component
@Profile("benchmark")
public class ChaosController {

    /** {@code app.benchmark.chaos.*}; a blank proxy name switches that fault off. */
    public record Settings(String toxiproxyUrl, String latencyProxy, long latencyMs,
                           String outageProxy, long outageStartMs, long outageDurationMs) {

        public static final Settings NONE = new Settings("http://localhost:8474", "", 0, "", 0, 0);

        public Settings {
            if (latencyMs < 0 || outageStartMs < 0 || outageDurationMs < 0) {
                throw new IllegalArgumentException("app.benchmark.chaos times must not be negative");
            }
            if (!outageProxy.isBlank() && outageDurationMs == 0) {
                throw new IllegalArgumentException("app.benchmark.chaos.outage-duration-ms must be positive");
            }
        }

        static Settings from(Environment env) {
            String prefix = "app.benchmark.chaos.";
            return new Settings(
                    env.getProperty(prefix + "toxiproxy-url", NONE.toxiproxyUrl()),
                    env.getProperty(prefix + "latency-proxy", ""),
                    env.getProperty(prefix + "latency-ms", Long.class, 0L),
                    env.getProperty(prefix + "outage-proxy", ""),
                    env.getProperty(prefix + "outage-start-ms", Long.class, 0L),
                    env.getProperty(prefix + "outage-duration-ms", Long.class, 0L));
        }

        boolean active() {
            return (!latencyProxy.isBlank() && latencyMs > 0) || !outageProxy.isBlank();
        }
    }

    /** The few Toxiproxy HTTP calls the scenarios need. */
    public static final class Toxiproxy {

        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final String baseUrl;

        public Toxiproxy(String baseUrl) {
            this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        }

        /** Re-enables every proxy and removes every toxic. */
        public void reset() {
            send("POST", "/reset", "");
        }

        public void setEnabled(String proxy, boolean enabled) {
            send("POST", "/proxies/" + proxy, "{\"enabled\":" + enabled + "}");
        }

        public void addLatency(String proxy, long millis) {
            send("POST", "/proxies/" + proxy + "/toxics", "{\"name\":\"latency\",\"type\":\"latency\","
                    + "\"stream\":\"downstream\",\"attributes\":{\"latency\":" + millis + "}}");
        }

        private void send(String method, String path, String body) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body))
                    .build();
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 300) {
                    throw new IllegalStateException("Toxiproxy " + method + " " + path + " answered "
                            + response.statusCode() + ": " + response.body());
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Toxiproxy unreachable at " + baseUrl
                        + " (start it with docker-compose.chaos.yml)", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while calling Toxiproxy", e);
            }
        }
    }

    /** Something that happened to the network during a run, {@code elapsedMs} after the load started. */
    public record Event(long elapsedMs, String event) {
    }

    private static final Logger log = LoggerFactory.getLogger(ChaosController.class);

    private final Settings settings;
    private final Toxiproxy toxiproxy;
    private final Path rawDirectory;
    private final List<Event> events = Collections.synchronizedList(new ArrayList<>());
    private ScheduledExecutorService scheduler;
    private long startNanos;

    @Autowired
    public ChaosController(Environment environment, BenchmarkProperties properties) {
        this(Settings.from(environment), Path.of(properties.outputDir()).resolve(BenchmarkOutput.RAW_DIRECTORY));
    }

    ChaosController(Settings settings, Path rawDirectory) {
        this.settings = settings;
        this.toxiproxy = new Toxiproxy(settings.toxiproxyUrl());
        this.rawDirectory = rawDirectory;
    }

    public Settings settings() {
        return settings;
    }

    /** Right before the measured load: latency on, outage scheduled. */
    public void beforeLoad(String runId) {
        events.clear();
        if (!settings.active()) {
            return;
        }
        toxiproxy.reset();
        startNanos = System.nanoTime();
        if (!settings.latencyProxy().isBlank() && settings.latencyMs() > 0) {
            toxiproxy.addLatency(settings.latencyProxy(), settings.latencyMs());
            record("latency_on " + settings.latencyProxy() + " " + settings.latencyMs() + "ms");
        }
        if (!settings.outageProxy().isBlank()) {
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    runnable -> Thread.ofPlatform().name("chaos-outage").daemon().unstarted(runnable));
            scheduler.schedule(() -> outage(false), settings.outageStartMs(), TimeUnit.MILLISECONDS);
            scheduler.schedule(() -> outage(true), settings.outageStartMs() + settings.outageDurationMs(),
                    TimeUnit.MILLISECONDS);
        }
        log.info("{}: chaos {}", runId, settings);
    }

    /** After the load and before quiescence: an outage still running ends on schedule first. */
    public void awaitOutageEnd() {
        try {
            if (scheduler != null) {
                scheduler.shutdown();
                // An outage that has not ended yet still ends on schedule, so the timeline is complete.
                if (!scheduler.awaitTermination(settings.outageStartMs() + settings.outageDurationMs() + 5000,
                        TimeUnit.MILLISECONDS)) {
                    scheduler.shutdownNow();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** After quiescence, also when the run failed: resets the proxies and writes the events. */
    public List<Event> afterRun(String runId) {
        if (!settings.active()) {
            return List.of();
        }
        try {
            awaitOutageEnd();
        } finally {
            scheduler = null;
            toxiproxy.reset();
        }
        List<Event> copy;
        synchronized (events) {
            copy = List.copyOf(events);
        }
        writeEvents(runId, copy);
        return copy;
    }

    private void outage(boolean end) {
        try {
            toxiproxy.setEnabled(settings.outageProxy(), end);
            record((end ? "outage_end " : "outage_start ") + settings.outageProxy());
        } catch (RuntimeException e) {
            log.error("Chaos: could not {} {}: {}", end ? "restore" : "cut off", settings.outageProxy(), e.getMessage());
        }
    }

    private void record(String event) {
        events.add(new Event((System.nanoTime() - startNanos) / 1_000_000, event));
    }

    private void writeEvents(String runId, List<Event> runEvents) {
        StringBuilder out = new StringBuilder("elapsed_ms,event\n");
        runEvents.forEach(e -> out.append(e.elapsedMs()).append(',').append(e.event()).append('\n'));
        try {
            Files.createDirectories(rawDirectory);
            Files.writeString(rawDirectory.resolve(runId + "-events.csv"), out, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write the chaos events of " + runId, e);
        }
    }
}
