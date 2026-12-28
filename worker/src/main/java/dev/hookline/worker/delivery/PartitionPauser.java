package dev.hookline.worker.delivery;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.common.TopicPartition;

/**
 * ★ Pauses and resumes partitions of the delivery consumer, for more than one reason at a time
 * (docs/04-low-level-design.md §4.3).
 *
 * <p>Two independent reasons can pause the same partition:
 * <ul>
 *   <li>{@link Reason#WINDOW_FULL}: too many records polled but not committable (backpressure).</li>
 *   <li>{@link Reason#NOT_DUE}: the next record's {@code dueAt} is in the future (retry and deferred topics).</li>
 * </ul>
 * A partition resumes only when <i>no</i> reason is left. Without this bookkeeping, the window code could resume a
 * partition that is still waiting for its due time, or the reverse.
 *
 * <p>Why pause instead of sleeping: a paused partition returns no records, but {@code poll()} keeps running, so the
 * consumer stays in its group. Sleeping past {@code max.poll.interval.ms} would get it kicked out.
 *
 * <p>Due times are checked by the loop on every iteration ({@link #resumeDue}), at most 100 ms late, so no timer
 * thread ever touches the consumer. Only the consumer loop thread calls this class (KafkaConsumer is not
 * thread-safe).
 */
public final class PartitionPauser {

    public enum Reason { WINDOW_FULL, NOT_DUE }

    private final Consumer<?, ?> consumer;
    private final Map<TopicPartition, Set<Reason>> reasons = new HashMap<>();
    private final Map<TopicPartition, Long> dueAt = new HashMap<>();

    public PartitionPauser(Consumer<?, ?> consumer) {
        this.consumer = consumer;
    }

    public void pause(TopicPartition partition, Reason reason) {
        Set<Reason> current = reasons.computeIfAbsent(partition, p -> EnumSet.noneOf(Reason.class));
        boolean wasRunning = current.isEmpty();
        current.add(reason);
        if (wasRunning) {
            consumer.pause(List.of(partition));
        }
    }

    /** Pause until {@code epochMillis}; {@link #resumeDue} lifts it. */
    public void pauseUntil(TopicPartition partition, long epochMillis) {
        dueAt.put(partition, epochMillis);
        pause(partition, Reason.NOT_DUE);
    }

    public void resume(TopicPartition partition, Reason reason) {
        Set<Reason> current = reasons.get(partition);
        if (current == null || !current.remove(reason)) {
            return;
        }
        if (reason == Reason.NOT_DUE) {
            dueAt.remove(partition);
        }
        if (current.isEmpty()) {
            reasons.remove(partition);
            consumer.resume(List.of(partition));
        }
    }

    /** Lifts {@link Reason#NOT_DUE} from every partition whose time has come. */
    public void resumeDue(long nowMillis) {
        List<TopicPartition> due = new ArrayList<>();
        dueAt.forEach((partition, at) -> {
            if (at <= nowMillis) {
                due.add(partition);
            }
        });
        due.forEach(partition -> resume(partition, Reason.NOT_DUE));
    }

    /** How many partitions are paused for {@code reason} (metrics). */
    public int count(Reason reason) {
        int n = 0;
        for (Set<Reason> current : reasons.values()) {
            if (current.contains(reason)) {
                n++;
            }
        }
        return n;
    }

    public boolean isPaused(TopicPartition partition, Reason reason) {
        Set<Reason> current = reasons.get(partition);
        return current != null && current.contains(reason);
    }

    /**
     * The partitions left this consumer. Kafka drops its own pause state with them, so ours goes too; if a
     * partition comes back it starts unpaused.
     */
    public void forget(Collection<TopicPartition> removed) {
        removed.forEach(partition -> {
            reasons.remove(partition);
            dueAt.remove(partition);
        });
    }
}
