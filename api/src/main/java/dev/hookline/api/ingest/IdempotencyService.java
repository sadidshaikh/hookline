package dev.hookline.api.ingest;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

/**
 * Ingest idempotency in Redis (docs/04-low-level-design.md §2, FR-5).
 *
 * <p>A key moves through two states, stored as one string value:
 * <pre>
 *   (absent) --begin--> PENDING:&lt;eventId&gt;:&lt;bodyHash&gt;   (TTL 60 s)
 *                         |-- Kafka confirmed --> DONE:&lt;eventId&gt;:&lt;bodyHash&gt;   (TTL 24 h)
 *                         '-- Kafka failed ----> (absent again, so the client's retry can succeed)
 * </pre>
 *
 * <p><b>Why not just SET NX "done" before publishing?</b> If the publish then fails, the client's retry is told
 * "already done" for an event that was never stored: a lost event. Marking the key PENDING first, and DONE only
 * after Kafka confirms, closes that.
 *
 * <p><b>Why compare before writing or deleting?</b> Each request only touches the key if it still holds <i>its own</i>
 * PENDING value. Otherwise a slow request whose PENDING key expired could delete or overwrite the key of another
 * request that claimed it afterwards.
 *
 * <p><b>Redis is a fast filter, not the guarantee.</b> If Redis forgets a key (it expired after a crash, or Redis was
 * down and we failed open), a repeat request publishes again. Because the eventId is derived from the key
 * ({@code Ids.eventIdForKey}), the repeat has the same eventId, deliveryIds and webhook-ids, so nothing reaches a
 * receiver twice as a new webhook (docs/05 §1.6).
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    static final String PENDING = "PENDING";
    static final String DONE = "DONE";

    /**
     * Atomically: if the key exists, return its value; otherwise set it to our PENDING value and return nil.
     * One round trip, and no gap between "check" and "set" for a concurrent request to slip into.
     */
    private static final RedisScript<String> BEGIN = RedisScript.of("""
            local current = redis.call('GET', KEYS[1])
            if current then
              return current
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            return nil
            """, String.class);

    /**
     * Mark DONE, but only if the key still holds our PENDING value, or is gone (our PENDING expired while Kafka
     * was slow; the event *was* stored, so recording DONE is correct). Never overwrite another request's value.
     */
    private static final RedisScript<Long> COMPLETE = RedisScript.of("""
            local current = redis.call('GET', KEYS[1])
            if current == false or current == ARGV[1] then
              redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
              return 1
            end
            return 0
            """, Long.class);

    /** Delete the key only if it still holds our PENDING value (compare-and-delete). */
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final IngestProperties properties;
    private final Counter redisErrors;

    public IdempotencyService(StringRedisTemplate redis, IngestProperties properties, MeterRegistry meters) {
        this.redis = redis;
        this.properties = properties;
        this.redisErrors = Counter.builder("hookline.ingest.idempotency.redis.errors")
                .description("Redis calls that failed during ingest idempotency; ingest failed open")
                .register(meters);
    }

    /** What {@link #begin} found. */
    public sealed interface Begin {
        /** We own the key now: publish, then call {@link #complete} or {@link #release}. */
        record Claimed(Claim claim) implements Begin {
        }

        /** A previous request finished. {@code sameBody} decides between 200 and 422. */
        record AlreadyDone(UUID eventId, boolean sameBody) implements Begin {
        }

        /** Another request holds the key right now: 409. */
        record InProgress() implements Begin {
        }

        /** Redis could not be reached: publish without the check (fail open, docs/05 §1.2). */
        record Unavailable() implements Begin {
        }
    }

    /** Proof of ownership, passed back to {@link #complete} and {@link #release}. */
    public record Claim(String redisKey, String pendingValue, UUID eventId, String bodyHash) {
    }

    public Begin begin(UUID tenantId, UUID appId, String idempotencyKey, UUID eventId, String bodyHash) {
        String key = redisKey(tenantId, appId, idempotencyKey);
        String pending = value(PENDING, eventId, bodyHash);
        String current;
        try {
            current = redis.execute(BEGIN, List.of(key), pending, Long.toString(properties.pendingTtl().toMillis()));
        } catch (DataAccessException e) {
            redisErrors.increment();
            log.warn("Redis unavailable for idempotency check; accepting without it: {}", e.getMessage());
            return new Begin.Unavailable();
        }
        if (current == null) {
            return new Begin.Claimed(new Claim(key, pending, eventId, bodyHash));
        }
        return parse(current, bodyHash);
    }

    /** After Kafka confirmed. A Redis error is only logged: the PENDING key expires and a retry is harmless. */
    public void complete(Claim claim) {
        try {
            redis.execute(COMPLETE, List.of(claim.redisKey()), claim.pendingValue(),
                    value(DONE, claim.eventId(), claim.bodyHash()), Long.toString(properties.doneTtl().toMillis()));
        } catch (DataAccessException e) {
            redisErrors.increment();
            log.warn("Could not mark idempotency key done; it will expire in {}: {}", properties.pendingTtl(), e.getMessage());
        }
    }

    /**
     * After Kafka failed: remove our PENDING key so the client's retry is processed instead of getting 409.
     * If Redis fails here, the key expires on its own; until then the retry gets 409 and retries again.
     */
    public void release(Claim claim) {
        try {
            redis.execute(RELEASE, List.of(claim.redisKey()), claim.pendingValue());
        } catch (DataAccessException e) {
            redisErrors.increment();
            log.warn("Could not release idempotency key; it will expire in {}: {}", properties.pendingTtl(), e.getMessage());
        }
    }

    /** {@code idem:<tenantId>:<appId>:<key>}. The tenant's key goes last, so a ':' inside it can't be ambiguous. */
    static String redisKey(UUID tenantId, UUID appId, String idempotencyKey) {
        return "idem:" + tenantId + ":" + appId + ":" + idempotencyKey;
    }

    static String value(String state, UUID eventId, String bodyHash) {
        return state + ":" + eventId + ":" + bodyHash;
    }

    private static Begin parse(String current, String bodyHash) {
        String[] parts = current.split(":", 3);
        if (parts.length != 3) {
            // Not written by this code. Treat as busy rather than guess; it expires on its own.
            return new Begin.InProgress();
        }
        if (PENDING.equals(parts[0])) {
            return new Begin.InProgress();
        }
        return new Begin.AlreadyDone(UUID.fromString(parts[1]), parts[2].equals(bodyHash));
    }
}
