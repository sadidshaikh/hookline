package dev.hookline.mockreceiver;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import dev.hookline.common.signing.WebhookSecret;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * The receiver's bookkeeping in its own Redis (docs/06-testing-and-load-testing.md §2):
 * <ul>
 *   <li>{@code mr:secret:<n>}: the signing secret of receiver {@code n}, put there by the seed script.</li>
 *   <li>{@code mr:ids}: every {@code webhook-id} seen. {@code SADD} returns 1 for a new id, 0 for a duplicate.</li>
 *   <li>{@code mr:count:*}: unique, duplicate and bad-signature counters, which load tests reconcile against.</li>
 * </ul>
 */
@Component
public class ReceiverLedger {

    private static final String IDS = "mr:ids";
    private static final String COUNT = "mr:count:";

    private final StringRedisTemplate redis;
    private final LoadingCache<String, Optional<WebhookSecret>> secrets;

    public ReceiverLedger(StringRedisTemplate redis) {
        this.redis = redis;
        this.secrets = Caffeine.newBuilder()
                .maximumSize(100_000)
                .expireAfterWrite(Duration.ofMinutes(1))
                .build(n -> Optional.ofNullable(redis.opsForValue().get("mr:secret:" + n)).map(WebhookSecret::parse));
    }

    public Optional<WebhookSecret> secret(String receiver) {
        return secrets.get(receiver);
    }

    /** @return true if this webhook-id was not seen before */
    public boolean recordId(String webhookId) {
        Long added = redis.opsForSet().add(IDS, webhookId);
        boolean unique = added != null && added == 1;
        count(unique ? "unique" : "duplicate");
        return unique;
    }

    public void count(String counter) {
        redis.opsForValue().increment(COUNT + counter);
    }

    public Map<String, Long> stats() {
        Map<String, Long> stats = new LinkedHashMap<>();
        for (String counter : new String[] {"unique", "duplicate", "bad_signature"}) {
            String value = redis.opsForValue().get(COUNT + counter);
            stats.put(counter, value == null ? 0 : Long.parseLong(value));
        }
        return stats;
    }

    /** Clears seen ids and counters before a test run. Secrets are kept. */
    public void reset() {
        redis.delete(IDS);
        redis.delete(java.util.List.of(COUNT + "unique", COUNT + "duplicate", COUNT + "bad_signature"));
    }
}
