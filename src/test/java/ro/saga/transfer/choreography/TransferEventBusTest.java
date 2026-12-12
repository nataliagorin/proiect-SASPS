package ro.saga.transfer.choreography;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.TransferRequest;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransferEventBusTest {

    private static final long WAIT_SECONDS = 5;

    private final TransferEventBus bus = new TransferEventBus(new EventBusProperties(4, 1_000));
    private final List<String> seen = new CopyOnWriteArrayList<>();

    @AfterEach
    void closeBus() {
        bus.close();
    }

    @Test
    void aCompletedTransferPassesThroughTheChoreographyInOrder() throws InterruptedException {
        relay(TransferRequested.class, event -> new Debited(event.request(), 1));
        relay(Debited.class, event -> new FraudApproved(event.request(), event.transferId()));
        relay(FraudApproved.class, event -> new Credited(event.request(), event.transferId()));
        relay(Credited.class, event -> new Completed(event.request(), event.transferId()));
        CountDownLatch finished = finishOn(Completed.class);

        bus.publish(new TransferRequested(request("key-1")));

        assertThat(finished.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(seen).containsExactly("TransferRequested", "Debited", "FraudApproved", "Credited", "Completed");
    }

    @Test
    void aRejectedTransferIsCompensatedAfterTheFraudCheck() throws InterruptedException {
        relay(TransferRequested.class, event -> new Debited(event.request(), 1));
        relay(Debited.class, event -> new FraudRejected(event.request(), event.transferId(), "FRAUD_REJECTED"));
        relay(FraudRejected.class, event -> new Compensated(event.request(), event.transferId(), event.reason()));
        CountDownLatch finished = finishOn(Compensated.class);

        bus.publish(new TransferRequested(request("key-1")));

        assertThat(finished.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(seen).containsExactly("TransferRequested", "Debited", "FraudRejected", "Compensated");
    }

    @Test
    void eventsOfOneTransferAreDeliveredInPublishOrder() throws InterruptedException {
        List<Long> received = new CopyOnWriteArrayList<>();
        CountDownLatch all = new CountDownLatch(100);
        bus.subscribe(Debited.class, event -> {
            received.add(event.transferId());
            all.countDown();
        });

        LongStream.range(0, 100).forEach(id -> bus.publish(new Debited(request("key-1"), id)));

        assertThat(all.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(received).hasSize(100).isSorted();
    }

    @Test
    void everySubscriberOfAnEventTypeReceivesIt() throws InterruptedException {
        CountDownLatch bothReceived = new CountDownLatch(2);
        AtomicInteger otherType = new AtomicInteger();
        bus.subscribe(Completed.class, event -> bothReceived.countDown());
        bus.subscribe(Completed.class, event -> bothReceived.countDown());
        bus.subscribe(Compensated.class, event -> otherType.incrementAndGet());

        bus.publish(new Completed(request("key-1"), 1));

        assertThat(bothReceived.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(otherType).hasValue(0);
    }

    @Test
    void aFailingListenerDoesNotStopTheBus() throws InterruptedException {
        CountDownLatch received = new CountDownLatch(2);
        bus.subscribe(Credited.class, event -> {
            throw new IllegalStateException("Beta Bank unavailable");
        });
        bus.subscribe(Credited.class, event -> received.countDown());

        bus.publish(new Credited(request("key-1"), 1));
        bus.publish(new Credited(request("key-1"), 2));

        assertThat(received.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void closeDeliversQueuedEventsAndRejectsNewOnes() {
        AtomicInteger delivered = new AtomicInteger();
        bus.subscribe(Debited.class, event -> delivered.incrementAndGet());
        LongStream.range(0, 50).forEach(id -> bus.publish(new Debited(request("key-" + id), id)));

        bus.close();

        assertThat(delivered).hasValue(50);
        assertThatThrownBy(() -> bus.publish(new Debited(request("key-1"), 1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shut down");
    }

    @Test
    void closeInterruptsListenersStillRunningAfterTheTimeout() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        try (TransferEventBus shortBus = new TransferEventBus(new EventBusProperties(1, 50))) {
            shortBus.subscribe(Debited.class, event -> {
                started.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
            });
            shortBus.publish(new Debited(request("key-1"), 1));
            assertThat(started.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(interrupted.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void keysOfTwoCallersShareALaneNoMoreOftenThanAtRandom() {
        int lanes = 16;
        int keysPerCaller = 1_000;
        // At random two keys share a lane 1 time in 16; the plain String.hashCode gave 1 in 6 at offset 1.
        long randomShareWithMargin = keysPerCaller / lanes * 3 / 2;

        for (int offset = 0; offset <= 3; offset++) {
            int callerOffset = offset;
            long sharedLanes = LongStream.range(0, keysPerCaller)
                    .filter(index -> TransferEventBus.laneIndex("run-0-" + index, lanes)
                            == TransferEventBus.laneIndex("run-1-" + (index + callerOffset), lanes))
                    .count();
            assertThat(sharedLanes).as("offset %d", offset).isLessThanOrEqualTo(randomShareWithMargin);
        }
    }

    private <E extends TransferEvent> void relay(Class<E> type, Function<E, TransferEvent> next) {
        bus.subscribe(type, event -> {
            seen.add(type.getSimpleName());
            bus.publish(next.apply(event));
        });
    }

    private CountDownLatch finishOn(Class<? extends TransferEvent> type) {
        CountDownLatch finished = new CountDownLatch(1);
        bus.subscribe(type, event -> {
            seen.add(type.getSimpleName());
            finished.countDown();
        });
        return finished;
    }

    private static TransferRequest request(String key) {
        return new TransferRequest(key, Bank.ALPHA, 1, Bank.BETA, 2, new BigDecimal("10.00"));
    }
}
