package ro.saga.transfer.twophase;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Lock hold time of every committed V4 transfer, from the first PREPARE to the last COMMIT PREPARED. */
@Component
public class LockHoldRecorder {

    private final ConcurrentLinkedQueue<Double> millis = new ConcurrentLinkedQueue<>();

    void record(Duration held) {
        millis.add(held.toNanos() / 1e6);
    }

    /** Returns the times recorded since the last call, in milliseconds, and forgets them. */
    public List<Double> drainMillis() {
        List<Double> drained = new ArrayList<>();
        for (Double value; (value = millis.poll()) != null; ) {
            drained.add(value);
        }
        return drained;
    }
}
