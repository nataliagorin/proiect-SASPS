package ro.saga.transfer.choreography;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.choreography.event-bus")
public record EventBusProperties(int threads, long shutdownTimeoutMs) {

    public EventBusProperties {
        if (threads < 1) {
            throw new IllegalArgumentException("app.choreography.event-bus.threads must be at least 1");
        }
        if (shutdownTimeoutMs < 0) {
            throw new IllegalArgumentException("app.choreography.event-bus.shutdown-timeout-ms must not be negative");
        }
    }
}
