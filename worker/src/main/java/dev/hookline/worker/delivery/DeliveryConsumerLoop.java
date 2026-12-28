package dev.hookline.worker.delivery;

import dev.hookline.worker.delivery.PartitionPauser.Reason;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ★ The delivery engine's consumer: a plain {@code KafkaConsumer} loop that sends records to receivers in parallel
 * and commits offsets out of order (docs/04-low-level-design.md §4.2–4.3, §4.9; ADR-008).
 *
 * <p><b>Why not {@code @KafkaListener}.</b> A listener handles a poll's records and then commits. One receiver that
 * takes 2 s would hold up every record polled with it, and with 10% slow endpoints nearly every poll has one. Here
 * each record runs on its own virtual thread right away; a slow one holds back only the <i>commit</i>
 * ({@link OffsetTracker}), never other records' work.
 *
 * <p><b>Threads.</b> One platform thread runs this loop and is the only one touching the consumer, the tracker and
 * the pauser (KafkaConsumer is not thread-safe). Worker threads report a finished record by putting it on
 * {@code completions}; the loop drains that queue. So no locks are needed.
 *
 * <pre>
 * loop:
 *   poll(100 ms)                 (also runs rebalance callbacks and commit callbacks, on this thread)
 *   for each partition, records in order:
 *     not due yet → seek back to it, pause the partition until its due time, skip the rest of the partition
 *     else        → tracker.started → submit to a virtual thread
 *   drain completions → tracker.done
 *   window: pause partitions with ≥ W pending, resume at ≤ W/2
 *   resume partitions whose due time has come
 *   every 1 s: commitAsync(committable offsets)
 * </pre>
 *
 * <p><b>Guarantee.</b> An offset is committed only when its record and every earlier one are done, and "done" means
 * the results are confirmed by Kafka. A crash anywhere re-reads from the last commit: duplicates are possible
 * (same {@code webhook-id}), loss is not.
 *
 * <p><b>Waiting is pausing, never sleeping.</b> A partition waiting for a due time (retry tiers wait up to 5 h) or
 * for its window is paused, and {@code poll()} keeps running, so the consumer stays in its group.
 */
public final class DeliveryConsumerLoop implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(DeliveryConsumerLoop.class);
    private static final Duration POLL_TIMEOUT = Duration.ofMillis(100);

    /** The processing step, run on a virtual thread. Throws only when stopping (InterruptedException). */
    @FunctionalInterface
    public interface RecordHandler {
        void handle(ConsumerRecord<String, byte[]> record) throws Exception;
    }

    private record Completion(TopicPartition partition, long offset) {
    }

    private final String name;
    private final Consumer<String, byte[]> consumer;
    private final Collection<String> topics;
    private final RecordHandler handler;
    private final ExecutorService workers;
    private final int window;
    private final Duration commitInterval;
    private final Duration grace;

    private final OffsetTracker tracker = new OffsetTracker();
    private final PartitionPauser pauser;
    private final BlockingQueue<Completion> completions = new LinkedBlockingQueue<>();
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean running = true;
    private long lastCommitNanos = System.nanoTime();

    // Metrics (M7). The loop thread computes a snapshot each iteration; the metrics scrape only reads it.
    private final LagAge lagAge = new LagAge();
    private final Timer retryLateness;
    private volatile Stats stats = Stats.EMPTY;

    /**
     * What a scrape sees of this loop.
     *
     * @param oldestTimestamp epoch millis of the oldest unfinished first-try record ({@link LagAge}), or
     *                        {@link Long#MAX_VALUE} if none
     */
    public record Stats(int inFlight, int pausedWindowFull, int pausedNotDue, long oldestTimestamp) {
        static final Stats EMPTY = new Stats(0, 0, 0, Long.MAX_VALUE);
    }

    public DeliveryConsumerLoop(String name, Consumer<String, byte[]> consumer, Collection<String> topics,
                                RecordHandler handler, ExecutorService workers, int window,
                                Duration commitInterval, Duration grace, Timer retryLateness) {
        this.name = name;
        this.consumer = consumer;
        this.topics = topics;
        this.handler = handler;
        this.workers = workers;
        this.window = window;
        this.commitInterval = commitInterval;
        this.grace = grace;
        this.pauser = new PartitionPauser(consumer);
        this.retryLateness = retryLateness;
    }

    @Override
    public void run() {
        try {
            consumer.subscribe(topics, new Rebalance());
            while (running) {
                ConsumerRecords<String, byte[]> records = consumer.poll(POLL_TIMEOUT);
                long now = System.currentTimeMillis();
                for (TopicPartition partition : records.partitions()) {
                    for (ConsumerRecord<String, byte[]> record : records.records(partition)) {
                        long dueAt = DueTime.of(record);
                        if (dueAt > now) {
                            waitUntilDue(partition, record, dueAt);
                            break; // the rest of this partition waits behind this record
                        }
                        dispatch(partition, record, dueAt, now);
                    }
                }
                drainCompletions();
                applyWindow();
                pauser.resumeDue(System.currentTimeMillis());
                commitIfDue();
                publishStats();
            }
        } catch (WakeupException e) {
            if (running) {
                throw e; // not from stop(): unexpected
            }
        } catch (RuntimeException e) {
            log.error("{}: consumer loop failed; its partitions will move to other consumers", name, e);
        } finally {
            shutdown();
            finished.countDown();
        }
    }

    /**
     * Due-time gate for the retry and deferred topics. A record that isn't due yet stops its partition:
     * <ol>
     *   <li>{@code seek} back to it, so the next fetch of this partition starts there again (the records already
     *       fetched behind it are dropped, not lost);</li>
     *   <li>pause the partition until its due time ({@link PartitionPauser.Reason#NOT_DUE}); {@code resumeDue}
     *       lifts that on a later iteration, at most one poll (100 ms) late.</li>
     * </ol>
     * Stopping the whole partition is right because each topic has one fixed delay: records behind this one were
     * written later, so they are due at about the same time or later (jitter can put one up to 10% ahead; it then
     * runs up to 10% late, never early). Records on {@code hookline.deliveries} have no due time.
     */
    private void waitUntilDue(TopicPartition partition, ConsumerRecord<String, byte[]> record, long dueAt) {
        consumer.seek(partition, record.offset());
        pauser.pauseUntil(partition, dueAt);
    }

    /** @param dueAt the record's due time, or 0 for a first try */
    private void dispatch(TopicPartition partition, ConsumerRecord<String, byte[]> record, long dueAt, long now) {
        long offset = record.offset();
        tracker.started(partition, offset);
        if (dueAt == 0) {
            lagAge.started(partition, offset, record.timestamp());
        } else {
            retryLateness.record(Duration.ofMillis(Math.max(0, now - dueAt))); // how late after its due time
        }
        workers.submit(() -> {
            try {
                handler.handle(record);
                completions.add(new Completion(partition, offset));
            } catch (InterruptedException e) {
                // Stopping: not done, so not committed; the next owner reads it again.
                Thread.currentThread().interrupt();
            } catch (Throwable e) {
                // The handler deals with everything itself; reaching here is a bug. Leaving the offset in flight
                // stalls this partition's commit (visible as lag) rather than losing the record.
                log.error("{}: record {}-{}@{} failed and stays uncommitted", name, record.topic(),
                        record.partition(), offset, e);
            }
        });
    }

    private void drainCompletions() {
        Completion done;
        while ((done = completions.poll()) != null) {
            markDone(done);
        }
    }

    private void markDone(Completion done) {
        tracker.done(done.partition, done.offset);
        lagAge.done(done.partition, done.offset);
    }

    private void publishStats() {
        stats = new Stats(tracker.inFlight(consumer.assignment()), pauser.count(Reason.WINDOW_FULL),
                pauser.count(Reason.NOT_DUE), lagAge.oldestTimestamp());
    }

    public Stats stats() {
        return stats;
    }

    /**
     * Backpressure: a partition with {@code window} records polled but not committable stops fetching until it is
     * down to half. A paused partition can still overshoot by one poll's records, which is fine.
     */
    private void applyWindow() {
        for (TopicPartition partition : consumer.assignment()) {
            int pending = tracker.pending(partition);
            if (pending >= window) {
                pauser.pause(partition, Reason.WINDOW_FULL);
            } else if (pending <= window / 2) {
                pauser.resume(partition, Reason.WINDOW_FULL);
            }
        }
    }

    private void commitIfDue() {
        if (System.nanoTime() - lastCommitNanos < commitInterval.toNanos()) {
            return;
        }
        lastCommitNanos = System.nanoTime();
        Map<TopicPartition, OffsetAndMetadata> offsets = tracker.committable();
        if (offsets.isEmpty()) {
            return;
        }
        // The callback runs inside a later poll(), on this thread.
        consumer.commitAsync(offsets, (committed, error) -> {
            if (error == null) {
                tracker.committed(committed);
            } else {
                log.warn("{}: async commit failed, will retry: {}", name, error.getMessage());
            }
        });
    }

    /**
     * Waits up to the grace period for in-flight records of {@code partitions} to finish, then commits what is
     * committable. Records still running after that are left to the next owner (they run twice).
     */
    private void finishAndCommit(Collection<TopicPartition> partitions) {
        long deadline = System.nanoTime() + grace.toNanos();
        try {
            while (tracker.inFlight(partitions) > 0 && System.nanoTime() < deadline) {
                Completion done = completions.poll(50, TimeUnit.MILLISECONDS);
                if (done != null) {
                    markDone(done);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        drainCompletions();
        int left = tracker.inFlight(partitions);
        if (left > 0) {
            log.warn("{}: {} records still in flight after {}; the next owner will re-send them", name, left, grace);
        }
        Map<TopicPartition, OffsetAndMetadata> offsets = tracker.committable(partitions);
        if (!offsets.isEmpty()) {
            try {
                commitSync(offsets);
                tracker.committed(offsets);
            } catch (RuntimeException e) {
                log.warn("{}: final commit failed; uncommitted records will be re-read: {}", name, e.getMessage());
            }
        }
    }

    /**
     * {@code wakeup()} is one-shot: if {@link #stop} ran while the loop was outside {@code poll()}, the pending wakeup
     * fires in the next blocking call, which may be this final commit. Retrying once consumes it.
     */
    private void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets) {
        try {
            consumer.commitSync(offsets);
        } catch (WakeupException pendingStop) {
            consumer.commitSync(offsets);
        }
    }

    /** Called on this thread from inside poll(). Cooperative rebalancing: only partitions that really move. */
    private final class Rebalance implements ConsumerRebalanceListener {

        @Override
        public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
            if (partitions.isEmpty()) {
                return;
            }
            log.info("{}: partitions revoked: {}", name, partitions);
            finishAndCommit(partitions);
            tracker.remove(partitions);
            pauser.forget(partitions);
            lagAge.forget(partitions);
        }

        /** Lost (e.g. this consumer was too slow to poll): another consumer may already own them, so no commit. */
        @Override
        public void onPartitionsLost(Collection<TopicPartition> partitions) {
            log.warn("{}: partitions lost: {}", name, partitions);
            tracker.remove(partitions);
            pauser.forget(partitions);
            lagAge.forget(partitions);
        }

        @Override
        public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
            if (!partitions.isEmpty()) {
                log.info("{}: partitions assigned: {}", name, partitions);
            }
        }
    }

    private void shutdown() {
        try {
            List<TopicPartition> owned = new ArrayList<>(consumer.assignment());
            finishAndCommit(owned);
        } finally {
            consumer.close(); // leaves the group, so the partitions move at once
            stats = Stats.EMPTY;
            log.info("{}: stopped", name);
        }
    }

    /** Graceful stop: finish in-flight work (up to the grace period), commit, leave the group. */
    public void stop() {
        running = false;
        consumer.wakeup();
    }

    public boolean awaitStopped(Duration timeout) throws InterruptedException {
        return finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }
}
