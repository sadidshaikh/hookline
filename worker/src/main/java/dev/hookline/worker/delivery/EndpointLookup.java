package dev.hookline.worker.delivery;

import dev.hookline.common.signing.WebhookSecret;
import dev.hookline.worker.cache.StaleOnErrorCache;
import dev.hookline.worker.config.WorkerProperties;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * endpointId → URL, secret, status and rate limit, for the delivery engine. Same rules as the fan-out cache
 * ({@link StaleOnErrorCache}): at most 30 s old while Postgres is up, the last good value kept if it is down.
 *
 * <p>A deleted endpoint is cached as empty, which the processor turns into outcome {@code ENDPOINT_DELETED}.
 * A delivery only exists for an endpoint fan-out saw, so "not found" means it was deleted since.
 */
@Component
public class EndpointLookup {

    private final StaleOnErrorCache<UUID, Optional<EndpointConfig>> cache;

    public EndpointLookup(JdbcClient jdbc, WorkerProperties properties, Clock clock) {
        this.cache = new StaleOnErrorCache<>("delivery-endpoints", 200_000, id -> load(jdbc, id),
                properties.cache().endpointRefresh(), Duration.ofSeconds(5), Duration.ofHours(1), clock);
    }

    /** @throws org.springframework.dao.DataAccessException if not cached and Postgres can't be reached */
    public Optional<EndpointConfig> find(UUID endpointId) {
        return cache.get(endpointId);
    }

    private static Optional<EndpointConfig> load(JdbcClient jdbc, UUID id) {
        return jdbc.sql("select url, secret, status, rate_limit_per_sec from endpoints where id = ?")
                .param(id)
                .query((rs, n) -> new EndpointConfig(id, URI.create(rs.getString("url")),
                        WebhookSecret.parse(rs.getString("secret")), "active".equals(rs.getString("status")),
                        rs.getInt("rate_limit_per_sec")))
                .optional();
    }
}
