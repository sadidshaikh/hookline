package dev.hookline.worker.history;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.stereotype.Component;

/**
 * How far behind the history writer is, in time (docs/05 §2, "History falling behind"): the produce timestamp of
 * the oldest record in a batch that is being written and hasn't succeeded yet.
 *
 * <p>Each listener thread has at most one batch in progress. A batch that fails stays registered while the error
 * handler retries it (e.g. Postgres is down), so the age keeps growing until it is written. When the writer keeps
 * up, batches finish in milliseconds and the age stays near 0.
 */
@Component
public class HistoryLag {

    private final Map<Long, Long> oldestInProgress = new ConcurrentHashMap<>(); // listener thread → produced at

    public HistoryLag(MeterRegistry meters) {
        Gauge.builder("hookline.history.lag.age", this::ageSeconds).baseUnit("seconds")
                .description("Age of the oldest record whose batch isn't written yet").register(meters);
    }

    /** Runs {@code write} for a batch, tracking its oldest record until it succeeds. */
    void track(List<? extends ConsumerRecord<?, ?>> records, Runnable write) {
        long thread = Thread.currentThread().threadId();
        long oldest = records.stream().mapToLong(ConsumerRecord::timestamp).min().orElse(System.currentTimeMillis());
        oldestInProgress.put(thread, oldest);
        write.run(); // throws on failure: the entry stays while the batch is retried
        oldestInProgress.remove(thread);
    }

    private double ageSeconds() {
        long oldest = oldestInProgress.values().stream().mapToLong(Long::longValue).min().orElse(Long.MAX_VALUE);
        return oldest == Long.MAX_VALUE ? 0 : Math.max(0, System.currentTimeMillis() - oldest) / 1000.0;
    }
}
