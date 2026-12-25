package dev.hookline.worker.fanout;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import dev.hookline.worker.config.WorkerProperties;
import java.sql.Array;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * appId → its active endpoints, so fan-out reads Postgres about once per app per 30 s instead of once per event.
 *
 * <ul>
 *   <li><b>Stale on error:</b> after 30 s the next read triggers a background reload and gets the current list
 *       meanwhile. If Postgres is down the reload fails and the last good list stays in use (docs/05 §1.3), so
 *       fan-out keeps working for every app it has seen.</li>
 *   <li><b>A miss while Postgres is down</b> throws. The fan-out batch then fails and is retried with backoff:
 *       the event waits, it is never skipped.</li>
 *   <li><b>Up to 30 s stale by design:</b> an endpoint created or disabled just now may not be seen yet
 *       (docs/04-low-level-design.md §3).</li>
 * </ul>
 */
@Component
public class EndpointCache {

    private final LoadingCache<UUID, List<FanoutTarget>> cache;

    public EndpointCache(JdbcClient jdbc, WorkerProperties properties) {
        Duration refresh = properties.cache().endpointRefresh();
        this.cache = Caffeine.newBuilder()
                .maximumSize(100_000)
                .refreshAfterWrite(refresh)
                // Stop serving a list that has not been confirmed for this long, even if Postgres is still down.
                .expireAfterWrite(Duration.ofHours(1))
                .build(appId -> load(jdbc, appId));
    }

    /**
     * @throws org.springframework.dao.DataAccessException if the app is not cached and Postgres can't be reached
     */
    public List<FanoutTarget> activeEndpoints(UUID appId) {
        return cache.get(appId);
    }

    /** Uses the partial index {@code endpoints_app_active}. An app with no endpoints caches an empty list. */
    private static List<FanoutTarget> load(JdbcClient jdbc, UUID appId) {
        return jdbc.sql("select id, event_types from endpoints where app_id = ? and status = 'active'")
                .param(appId)
                .query((rs, n) -> {
                    Array types = rs.getArray("event_types");
                    return new FanoutTarget(rs.getObject("id", UUID.class),
                            types == null ? Set.of() : Set.copyOf(Arrays.asList((String[]) types.getArray())));
                })
                .list();
    }
}
