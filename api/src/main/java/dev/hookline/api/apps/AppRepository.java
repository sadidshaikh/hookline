package dev.hookline.api.apps;

import dev.hookline.common.ids.Ids;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Every query is scoped by {@code tenant_id}: that is what keeps tenants apart. */
@Repository
public class AppRepository {

    private final JdbcClient jdbc;

    public AppRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @throws DuplicateKeyException if the tenant already has an app with this uid
     */
    public App create(UUID tenantId, String uid, String name) {
        return jdbc.sql("""
                        insert into applications (id, tenant_id, uid, name)
                        values (?, ?, ?, ?)
                        returning id, tenant_id, uid, name, created_at
                        """)
                .params(Ids.newV7(), tenantId, uid, name)
                .query(AppRepository::map)
                .single();
    }

    public Optional<App> find(UUID tenantId, String uid) {
        return jdbc.sql("select id, tenant_id, uid, name, created_at from applications where tenant_id = ? and uid = ?")
                .params(tenantId, uid)
                .query(AppRepository::map)
                .optional();
    }

    /** Up to {@code limit} apps with an id after {@code afterId}, oldest first. */
    public List<App> list(UUID tenantId, UUID afterId, int limit) {
        return jdbc.sql("""
                        select id, tenant_id, uid, name, created_at from applications
                        where tenant_id = ? and id > ?
                        order by id
                        limit ?
                        """)
                .params(tenantId, afterId, limit)
                .query(AppRepository::map)
                .list();
    }

    static App map(ResultSet rs, int row) throws SQLException {
        return new App(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("uid"),
                rs.getString("name"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
