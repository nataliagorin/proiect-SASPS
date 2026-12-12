package ro.saga.transfer.choreography;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * Each transfer key is bound to one single-threaded lane, so the events of a transfer are handled one at a time
 * and in publish order, while different transfers run in parallel on the other lanes.
 */
@Component
public class TransferEventBus implements AutoCloseable {

    public static final String THREAD_PREFIX = "v3-event-bus-";
    public static final String TRANSFER_KEY_MDC = "transferKey";

    private static final Logger log = LoggerFactory.getLogger(TransferEventBus.class);
    private static final int MURMUR3_MULTIPLIER_1 = 0x85ebca6b;
    private static final int MURMUR3_MULTIPLIER_2 = 0xc2b2ae35;

    private final Map<Class<? extends TransferEvent>, List<TransferEventListener<TransferEvent>>> listeners =
            new ConcurrentHashMap<>();
    private final List<ExecutorService> lanes;
    private final long shutdownTimeoutMs;

    public TransferEventBus(EventBusProperties properties) {
        this.lanes = IntStream.range(0, properties.threads())
                .mapToObj(TransferEventBus::newLane)
                .toList();
        this.shutdownTimeoutMs = properties.shutdownTimeoutMs();
    }

    public <E extends TransferEvent> void subscribe(Class<E> type, TransferEventListener<? super E> listener) {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        listeners.computeIfAbsent(type, ignored -> new CopyOnWriteArrayList<>())
                .add(event -> listener.on(type.cast(event)));
    }

    public void publish(TransferEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        ExecutorService lane = laneFor(event.transferKey());
        for (TransferEventListener<TransferEvent> listener : listeners.getOrDefault(event.getClass(), List.of())) {
            try {
                lane.execute(() -> deliver(event, listener));
            } catch (RejectedExecutionException e) {
                throw new IllegalStateException("The event bus is shut down; " + describe(event) + " was not delivered", e);
            }
        }
    }

    @Override
    public void close() {
        lanes.forEach(ExecutorService::shutdown);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownTimeoutMs);
        try {
            for (ExecutorService lane : lanes) {
                lane.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int undelivered = lanes.stream().mapToInt(lane -> lane.shutdownNow().size()).sum();
        if (undelivered > 0) {
            log.warn("Event bus closed with {} undelivered events; their transfers stay PENDING until recovery",
                    undelivered);
        }
    }

    private void deliver(TransferEvent event, TransferEventListener<TransferEvent> listener) {
        MDC.put(TRANSFER_KEY_MDC, event.transferKey());
        try {
            listener.on(event);
        } catch (RuntimeException e) {
            log.error("A listener failed on {}", describe(event), e);
        } finally {
            MDC.remove(TRANSFER_KEY_MDC);
        }
    }

    private ExecutorService laneFor(String transferKey) {
        return lanes.get(laneIndex(transferKey, lanes.size()));
    }

    // String.hashCode is linear in the characters, so keys that differ only in their last digits ("run-0-17",
    // "run-1-16") land on correlated lanes and two callers keep queueing behind each other. The murmur3 finalizer
    // spreads every input bit over the low bits used by the modulo.
    static int laneIndex(String transferKey, int laneCount) {
        int hash = transferKey.hashCode();
        hash ^= hash >>> 16;
        hash *= MURMUR3_MULTIPLIER_1;
        hash ^= hash >>> 13;
        hash *= MURMUR3_MULTIPLIER_2;
        hash ^= hash >>> 16;
        return Math.floorMod(hash, laneCount);
    }

    private static ExecutorService newLane(int index) {
        return Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name(THREAD_PREFIX + index).daemon(true).factory());
    }

    private static String describe(TransferEvent event) {
        return event.getClass().getSimpleName() + " of transfer " + event.transferKey();
    }
}
