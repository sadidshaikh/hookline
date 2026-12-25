package dev.hookline.worker.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A read-through cache with the rules of docs/05 §1.3, used for endpoint configuration in the worker:
 *
 * <ul>
 *   <li><b>Fresh within {@code refresh} (30 s).</b> After that, the next read reloads <i>before</i> answering, so a
 *       value is never more than 30 s old while Postgres is up. (Caffeine's {@code refreshAfterWrite} doesn't give
 *       that: the first read after the interval still gets the old value, so on a quiet app a value could be hours
 *       old. Found in M5.)</li>
 *   <li><b>Stale on error.</b> If the reload fails, the last good value is served, and the reload is retried at
 *       most every {@code retryAfterError} (5 s), so a Postgres outage doesn't add a connection timeout to every
 *       read.</li>
 *   <li><b>Never older than {@code maxStale} (1 h).</b> Past that, a failed reload throws like a miss does.</li>
 *   <li><b>A miss with Postgres down throws.</b> The caller fails its batch and retries; nothing is skipped.</li>
 * </ul>
 *
 * Thread-safe. Two threads reloading the same key at once both query the database once; that is cheaper than
 * coordinating them.
 */
public final class StaleOnErrorCache<K, V> {

    private static final Logger log = LoggerFactory.getLogger(StaleOnErrorCache.class);

    private record Entry<V>(V value, Instant loadedAt, Instant nextLoadAt) {
    }

    private final String name;
    private final Cache<K, Entry<V>> entries;
    private final Function<K, V> loader;
    private final Duration refresh;
    private final Duration retryAfterError;
    private final Duration maxStale;
    private final Clock clock;

    public StaleOnErrorCache(String name, long maximumSize, Function<K, V> loader, Duration refresh,
                             Duration retryAfterError, Duration maxStale, Clock clock) {
        this.name = name;
        this.entries = Caffeine.newBuilder().maximumSize(maximumSize).build();
        this.loader = loader;
        this.refresh = refresh;
        this.retryAfterError = retryAfterError;
        this.maxStale = maxStale;
        this.clock = clock;
    }

    /** @throws RuntimeException from the loader, if there is no usable value */
    public V get(K key) {
        Instant now = clock.instant();
        Entry<V> entry = entries.getIfPresent(key);
        boolean usable = entry != null && entry.loadedAt.plus(maxStale).isAfter(now);
        if (usable && now.isBefore(entry.nextLoadAt)) {
            return entry.value;
        }
        try {
            V value = loader.apply(key);
            entries.put(key, new Entry<>(value, now, now.plus(refresh)));
            return value;
        } catch (RuntimeException e) {
            if (!usable) {
                throw e;
            }
            log.warn("{}: reload of {} failed, serving the value from {}: {}", name, key, entry.loadedAt,
                    e.getMessage());
            entries.put(key, new Entry<>(entry.value, entry.loadedAt, now.plus(retryAfterError)));
            return entry.value;
        }
    }
}
