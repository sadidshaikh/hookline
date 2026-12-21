package dev.hookline.api.ingest;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import dev.hookline.api.apps.AppRepository;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * (tenantId, appUid) → appId for ingest, so sending an event needs no Postgres read. Same policy as
 * {@code TenantCache}: refresh after 60 s, keep the last good value while Postgres is down.
 *
 * <p>Unknown apps are <b>not</b> cached: a tenant that creates an app and sends to it right away must not get a
 * cached 404. Only authenticated tenants can cause these lookups, so they can't be used to flood Postgres anonymously.
 */
@Component
public class AppCache {

    private record Key(UUID tenantId, String appUid) {
    }

    private final LoadingCache<Key, UUID> cache;

    public AppCache(AppRepository apps) {
        this.cache = Caffeine.newBuilder()
                .maximumSize(100_000)
                .refreshAfterWrite(Duration.ofSeconds(60))
                .expireAfterWrite(Duration.ofHours(1))
                // Returning null means "not found" and is not stored.
                .build(key -> apps.find(key.tenantId(), key.appUid()).map(app -> app.id()).orElse(null));
    }

    /**
     * @throws org.springframework.dao.DataAccessException if the app is not cached and Postgres can't be reached
     */
    public Optional<UUID> appId(UUID tenantId, String appUid) {
        return Optional.ofNullable(cache.get(new Key(tenantId, appUid)));
    }
}
