package dev.hookline.api.endpoints;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Every query is scoped by {@code tenant_id}; reads join the app to return its uid. */
@Repository
public class EndpointRepository {

    private static final String SELECT = """
            select e.id, e.tenant_id, e.app_id, a.uid as app_uid, e.url, e.event_types, e.rate_limit_per_sec,
                   e.status, e.disabled_reason, e.created_at, e.updated_at
            from endpoints e
            join applications a on a.id = e.app_id
            """;

    private final JdbcClient jdbc;

    public EndpointRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Endpoint create(UUID id, UUID tenantId, UUID appId, String url, List<String> eventTypes,
                           int rateLimitPerSec, String secret) {
        jdbc.sql("""
                        insert into endpoints (id, tenant_id, app_id, url, secret, event_types, rate_limit_per_sec)
                        values (?, ?, ?, ?, ?, ?::text[], ?)
                        """)
                .params(id, tenantId, appId, url, secret, eventTypes.toArray(String[]::new), rateLimitPerSec)
                .update();
        return find(tenantId, id).orElseThrow();
    }

    public Optional<Endpoint> find(UUID tenantId, UUID id) {
        return jdbc.sql(SELECT + "where e.id = ? and e.tenant_id = ?")
                .params(id, tenantId)
                .query(EndpointRepository::map)
                .optional();
    }

    /** Up to {@code limit} endpoints of an app with an id after {@code afterId}, oldest first. */
    public List<Endpoint> listByApp(UUID tenantId, UUID appId, UUID afterId, int limit) {
        return jdbc.sql(SELECT + "where e.tenant_id = ? and e.app_id = ? and e.id > ? order by e.id limit ?")
                .params(tenantId, appId, afterId, limit)
                .query(EndpointRepository::map)
                .list();
    }

    /**
     * Applies the non-null fields in one statement. Disabling sets {@code disabled_reason = 'manual'} unless the
     * endpoint is already disabled (keeping {@code gone} if a 410 disabled it); enabling clears the reason.
     *
     * @return whether a row of this tenant was updated
     */
    public boolean update(UUID tenantId, UUID id, String url, List<String> eventTypes, Integer rateLimitPerSec,
                          String status) {
        int rows = jdbc.sql("""
                        update endpoints set
                          url                = coalesce(?::text, url),
                          event_types        = coalesce(?::text[], event_types),
                          rate_limit_per_sec = coalesce(?::int, rate_limit_per_sec),
                          disabled_reason    = case
                                                 when ?::text = 'active' then null
                                                 when ?::text = 'disabled' and status = 'active' then 'manual'
                                                 else disabled_reason
                                               end,
                          status             = coalesce(?::text, status),
                          updated_at         = now()
                        where id = ? and tenant_id = ?
                        """)
                .params(url, eventTypes == null ? null : eventTypes.toArray(String[]::new), rateLimitPerSec,
                        status, status, status, id, tenantId)
                .update();
        return rows == 1;
    }

    /** @return whether a row of this tenant was deleted */
    public boolean delete(UUID tenantId, UUID id) {
        return jdbc.sql("delete from endpoints where id = ? and tenant_id = ?").params(id, tenantId).update() == 1;
    }

    static Endpoint map(ResultSet rs, int row) throws SQLException {
        Array types = rs.getArray("event_types");
        return new Endpoint(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("app_id", UUID.class),
                rs.getString("app_uid"),
                rs.getString("url"),
                types == null ? List.of() : Arrays.asList((String[]) types.getArray()),
                rs.getInt("rate_limit_per_sec"),
                rs.getString("status"),
                rs.getString("disabled_reason"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
