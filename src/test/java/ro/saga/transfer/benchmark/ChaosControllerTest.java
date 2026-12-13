package ro.saga.transfer.benchmark;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Against a local HTTP server standing in for Toxiproxy: which calls are made, when, and what is recorded. */
class ChaosControllerTest {

    @TempDir
    Path raw;

    private HttpServer server;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private String url;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " " + body);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void noSettingsMeansNoCallsAndNoEvents() {
        ChaosController chaos = new ChaosController(ChaosController.Settings.NONE, raw);

        chaos.beforeLoad("run");
        chaos.awaitOutageEnd();

        assertThat(chaos.afterRun("run")).isEmpty();
        assertThat(calls).isEmpty();
        assertThat(raw.resolve("run-events.csv")).doesNotExist();
    }

    @Test
    void latencyIsAddedForTheRunAndRemovedAfterwards() throws IOException {
        ChaosController chaos = new ChaosController(new ChaosController.Settings(url, "beta_bank", 200, "", 0, 0), raw);

        chaos.beforeLoad("run");
        chaos.afterRun("run");

        assertThat(calls).hasSize(3);
        assertThat(calls.get(0)).startsWith("POST /reset");
        assertThat(calls.get(1)).startsWith("POST /proxies/beta_bank/toxics")
                .contains("\"type\":\"latency\"").contains("\"latency\":200");
        assertThat(calls.get(2)).startsWith("POST /reset");
        assertThat(Files.readAllLines(raw.resolve("run-events.csv")))
                .first().isEqualTo("elapsed_ms,event");
        assertThat(Files.readAllLines(raw.resolve("run-events.csv")).get(1)).endsWith("latency_on beta_bank 200ms");
    }

    @Test
    void outageCutsTheBankOffOnScheduleAndRestoresIt() throws IOException {
        ChaosController chaos = new ChaosController(new ChaosController.Settings(url, "", 0, "beta_bank", 100, 200), raw);

        chaos.beforeLoad("run");
        chaos.awaitOutageEnd();
        List<ChaosController.Event> events = chaos.afterRun("run");

        assertThat(calls).extracting(c -> c.split(" ")[0] + " " + c.split(" ")[1]).containsExactly(
                "POST /reset", "POST /proxies/beta_bank", "POST /proxies/beta_bank", "POST /reset");
        assertThat(calls.get(1)).endsWith("{\"enabled\":false}");
        assertThat(calls.get(2)).endsWith("{\"enabled\":true}");
        assertThat(events).extracting(ChaosController.Event::event)
                .containsExactly("outage_start beta_bank", "outage_end beta_bank");
        assertThat(events.get(0).elapsedMs()).isBetween(90L, 1000L);
        assertThat(events.get(1).elapsedMs() - events.get(0).elapsedMs()).isBetween(150L, 1000L);
        assertThat(Files.readAllLines(raw.resolve("run-events.csv"))).hasSize(3);
    }

    @Test
    void anOutageNeedsADuration() {
        assertThatThrownBy(() -> new ChaosController.Settings(url, "", 0, "beta_bank", 100, 0))
                .hasMessageContaining("outage-duration-ms");
    }

    @Test
    void anUnreachableToxiproxyIsReportedClearly() {
        server.stop(0);
        ChaosController chaos = new ChaosController(new ChaosController.Settings(url, "beta_bank", 50, "", 0, 0), raw);

        assertThatThrownBy(() -> chaos.beforeLoad("run")).hasMessageContaining("docker-compose.chaos.yml");
    }
}
