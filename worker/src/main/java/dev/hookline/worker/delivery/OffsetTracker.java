package dev.hookline.worker.delivery;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

/**
 * ★ Decides which offsets the delivery consumer may commit, when records finish out of order
 * (docs/04-low-level-design.md §4.3, ADR-008).
 *
 * <p>Records of one partition are started in offset order but finish in any order: a POST to a slow receiver can
 * still be running while later records to fast receivers are done. Kafka stores one number per partition, "the next
 * offset to read", so the commit may only move past a record once it <i>and every record before it</i> are done.
 *
 * <p>Per partition, this keeps:
 * <ul>
 *   <li>{@code inFlight}: offsets started and not done yet.</li>
 *   <li>{@code doneBlocked}: offsets done, but above the lowest in-flight one, so not committable yet. Only kept to
 *       count them for the window (backpressure).</li>
 *   <li>{@code highestStarted}: the last offset handed out.</li>
 * </ul>
 *
 * <p>Committable offset = the lowest in-flight offset, or {@code highestStarted + 1} if nothing is in flight.
 *
 * <pre>
 *   started 10 11 12 13      done 11, 13      → in flight {10, 12}; commit 10 (nothing moves)
 *   done 10                                   → in flight {12};     commit 12 (10, 11 are safe)
 *   done 12                                   → in flight {};       commit 14 (everything up to 13)
 * </pre>
 *
 * <p>A crash re-reads everything from the committed offset, so done-but-blocked records (11, 13 above) run again.
 * That is the at-least-once trade-off; the window bounds how many records it can be.
 *
 * <p><b>Not thread-safe, on purpose.</b> Only the consumer loop thread calls it. Worker threads report finished
 * records through a queue that the loop drains, so there is no locking here at all.
 */
public final class OffsetTracker {

    private static final class PartitionState {
        final TreeSet<Long> inFlight = new TreeSet<>();
        final TreeSet<Long> doneBlocked = new TreeSet<>();
        long highestStarted = -1;
        /** The offset in the last commit Kafka confirmed; -1 if none yet. */
        long committed = -1;

        long committable() {
            return inFlight.isEmpty() ? highestStarted + 1 : inFlight.first();
        }
    }

    private final Map<TopicPartition, PartitionState> partitions = new HashMap<>();

    /**
     * A record was handed to a worker thread. Offsets must arrive in increasing order per partition, which is how
     * the consumer returns them.
     */
    public void started(TopicPartition partition, long offset) {
        PartitionState state = partitions.computeIfAbsent(partition, p -> new PartitionState());
        if (offset <= state.highestStarted) {
            throw new IllegalStateException(
                    "Offset " + offset + " started after " + state.highestStarted + " on " + partition);
        }
        state.inFlight.add(offset);
        state.highestStarted = offset;
    }

    /**
     * A record is fully handled (its results are confirmed by Kafka). Ignored if the partition was revoked in the
     * meantime: the new owner will re-read it from the last commit.
     */
    public void done(TopicPartition partition, long offset) {
        PartitionState state = partitions.get(partition);
        if (state == null || !state.inFlight.remove(offset)) {
            return;
        }
        if (state.inFlight.isEmpty()) {
            state.doneBlocked.clear();
            return;
        }
        state.doneBlocked.add(offset);
        // Everything below the (possibly new) lowest in-flight offset is now committable, so stop counting it.
        state.doneBlocked.headSet(state.inFlight.first()).clear();
    }

    /** Records polled but not yet committable: what the window limits. */
    public int pending(TopicPartition partition) {
        PartitionState state = partitions.get(partition);
        return state == null ? 0 : state.inFlight.size() + state.doneBlocked.size();
    }

    /** Records still running in the given partitions. */
    public int inFlight(Collection<TopicPartition> partitionsToCheck) {
        int count = 0;
        for (TopicPartition partition : partitionsToCheck) {
            PartitionState state = partitions.get(partition);
            count += state == null ? 0 : state.inFlight.size();
        }
        return count;
    }

    /** Offsets that moved since the last confirmed commit, ready for {@code commitAsync} / {@code commitSync}. */
    public Map<TopicPartition, OffsetAndMetadata> committable(Collection<TopicPartition> partitionsToCommit) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
        for (TopicPartition partition : partitionsToCommit) {
            PartitionState state = partitions.get(partition);
            if (state != null && state.highestStarted >= 0 && state.committable() > state.committed) {
                offsets.put(partition, new OffsetAndMetadata(state.committable()));
            }
        }
        return offsets;
    }

    public Map<TopicPartition, OffsetAndMetadata> committable() {
        return committable(partitions.keySet());
    }

    /**
     * Kafka confirmed a commit. Recorded only on confirmation, so a failed async commit is simply sent again next
     * time instead of being forgotten.
     */
    public void committed(Map<TopicPartition, OffsetAndMetadata> offsets) {
        offsets.forEach((partition, offset) -> {
            PartitionState state = partitions.get(partition);
            if (state != null) {
                state.committed = Math.max(state.committed, offset.offset());
            }
        });
    }

    /** The partition left this consumer (revoked or lost): forget it. Late {@link #done} calls are ignored. */
    public void remove(Collection<TopicPartition> removed) {
        removed.forEach(partitions::remove);
    }
}
