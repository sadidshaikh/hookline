package dev.hookline.api.auth;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import java.time.Duration;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * API key hash → tenant, so most requests don't touch Postgres (docs/03-architecture.md §5).
 *
 * <ul>
 *   <li><b>Refresh after 60 s</b>: the next request after that triggers a background reload and is served the
 *       current value meanwhile. If Postgres is down, the reload fails and the last good value stays in use, so
 *       known tenants keep working through a database outage (docs/05 §1).</li>
 *   <li><b>Expire after 1 h</b> without a successful load: a stale entry can't live forever.</li>
 *   <li><b>Unknown keys are cached too</b> (as empty), so someone sending random keys can't turn every request
 *       into a database query.</li>
 * </ul>
 */
@Component
public class TenantCache {

    private final LoadingCache<String, Optional<Tenant>> cache;

    public TenantCache(TenantRepository tenants) {
        this.cache = Caffeine.newBuilder()
                .maximumSize(100_000)
                .refreshAfterWrite(Duration.ofSeconds(60))
                .expireAfterWrite(Duration.ofHours(1))
                .build(tenants::findByApiKeyHash);
    }

    /**
     * @throws org.springframework.dao.DataAccessException if the key is not cached and Postgres can't be reached
     */
    public Optional<Tenant> findByApiKeyHash(String apiKeyHash) {
        return cache.get(apiKeyHash);
    }
}
