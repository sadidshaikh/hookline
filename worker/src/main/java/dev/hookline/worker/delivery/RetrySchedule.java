package dev.hookline.worker.delivery;

import dev.hookline.common.topics.Topics;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.DoubleSupplier;

/**
 * When each retry tier runs (docs/04-low-level-design.md §4.1).
 *
 * <pre>
 * tier 1: 30 s · tier 2: 5 min · tier 3: 30 min · tier 4: 2 h · tier 5: 5 h      (fast mode: 1, 2, 5, 10, 20 s)
 * deferred: 5 s                                                                  (fast mode: 1 s)
 * </pre>
 *
 * <p><b>Jitter is only ever added.</b> A due time is {@code now + delay + random(0 … jitterMax × delay)}. Records
 * in a partition are handled in order, so a record due later holds back the ones behind it. Keeping jitter
 * positive and small (≤ 10%) means a record can run up to 10% late, never early.
 *
 * <p>Each topic has one fixed delay. That is what lets the consumer pause a whole partition until its head record
 * is due: everything behind it is due at about the same time or later.
 */
public final class RetrySchedule {

    private final List<Duration> delays;
    private final double jitterMax;
    private final Duration deferredDelay;
    private final DoubleSupplier random;

    /** @param random returns a value in [0, 1); injectable so tests can pin the jitter */
    public RetrySchedule(List<Duration> delays, double jitterMax, Duration deferredDelay, DoubleSupplier random) {
        if (delays.size() != Topics.LAST_TIER) {
            throw new IllegalArgumentException("need " + Topics.LAST_TIER + " delays, got " + delays.size());
        }
        this.delays = List.copyOf(delays);
        this.jitterMax = jitterMax;
        this.deferredDelay = deferredDelay;
        this.random = random;
    }

    /** The base delay before a try of {@code tier} (1..5). */
    public Duration delay(int tier) {
        return delays.get(tier - 1);
    }

    /** When a try of {@code tier} becomes due, jitter included. */
    public Instant dueAt(int tier, Instant now) {
        return withJitter(now, delay(tier));
    }

    /** When a deferred try becomes due. */
    public Instant deferredDueAt(Instant now) {
        return withJitter(now, deferredDelay);
    }

    /**
     * For a 429: the smallest tier whose delay is at least {@code wait}, capped at the last tier. With no wait
     * (no or unreadable {@code Retry-After}) that is tier 1.
     */
    public int smallestTierCovering(Duration wait) {
        if (wait == null) {
            return 1;
        }
        for (int tier = 1; tier <= Topics.LAST_TIER; tier++) {
            if (delay(tier).compareTo(wait) >= 0) {
                return tier;
            }
        }
        return Topics.LAST_TIER;
    }

    private Instant withJitter(Instant now, Duration delay) {
        long jitterMillis = (long) (delay.toMillis() * jitterMax * random.getAsDouble());
        return now.plus(delay).plusMillis(jitterMillis);
    }
}
