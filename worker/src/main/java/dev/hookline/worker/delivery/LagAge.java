package dev.hookline.worker.delivery;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.apache.kafka.common.TopicPartition;

/**
 * How far behind one consumer loop is, in time: the produce timestamp of the oldest first-try record it has started
 * and not finished (docs/05 §2, "Delivery falling behind").
 *
 * <p>Why in-flight records are enough: the loop dispatches every record it polls at once, so the records running
 * now are the ones at the front of the backlog. With a 10-minute backlog they were produced 10 minutes ago. When it
 * is caught up, nothing is in flight for long and the age is near 0. A stuck partition (a hung call holding the
 * commit, or a full window) keeps its oldest record in flight, so the age keeps growing, which is what the alert
 * should see. Offset lag from the Kafka exporter covers the remaining case: a worker that isn't running at all.
 *
 * <p>Records with a due time (retry tiers, deferred) are left out: they wait on purpose. Their lateness is measured
 * separately, against the due time.
 *
 * <p>Only the loop thread calls this class.
 */
final class LagAge {

    private final Map<TopicPartition, NavigableMap<Long, Long>> timestamps = new HashMap<>(); // offset → produced at

    void started(TopicPartition partition, long offset, long producedAt) {
        timestamps.computeIfAbsent(partition, p -> new TreeMap<>()).put(offset, producedAt);
    }

    void done(TopicPartition partition, long offset) {
        NavigableMap<Long, Long> inFlight = timestamps.get(partition);
        if (inFlight != null) {
            inFlight.remove(offset);
        }
    }

    void forget(Collection<TopicPartition> partitions) {
        partitions.forEach(timestamps::remove);
    }

    /** @return epoch millis of the oldest unfinished first-try record, or {@link Long#MAX_VALUE} if there is none */
    long oldestTimestamp() {
        long oldest = Long.MAX_VALUE;
        // The lowest offset stands for the partition: within a partition, later offsets were written later (give or
        // take clock differences between producers, which are small next to the minutes the alert looks for).
        for (NavigableMap<Long, Long> inFlight : timestamps.values()) {
            if (!inFlight.isEmpty()) {
                oldest = Math.min(oldest, inFlight.firstEntry().getValue());
            }
        }
        return oldest;
    }
}
