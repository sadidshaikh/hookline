package dev.hookline.api.replay;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads what a replay needs: the delivery row and its event (type and payload). Every query is scoped by
 * {@code tenant_id}, so another tenant's delivery is simply not found (404).
 */
@Repository
public class ReplayRepository {

    /** A delivery with its event; {@code eventType} and {@code payload} are null if the event row isn't written yet. */
    public record ReplayRow(UUID deliveryId, UUID tenantId, UUID appId, UUID eventId, UUID endpointId,
                            String status, int replayNo, int attemptCount, Instant eventCreatedAt,
                            String eventType, String payload) {
    }

    private static final String SELECT = """
            select d.id, d.tenant_id, d.app_id, d.event_id, d.endpoint_id, d.status, d.replay_no, d.attempt_count,
                   d.created_at, e.event_type, e.payload
            from deliveries d
            left join events e on e.id = d.event_id
            """;

    private final JdbcClient jdbc;

    public ReplayRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<ReplayRow> find(UUID tenantId, UUID deliveryId) {
        return jdbc.sql(SELECT + "where d.id = ? and d.tenant_id = ?")
                .params(deliveryId, tenantId)
                .query(ReplayRepository::map)
                .optional();
    }

    public boolean endpointExists(UUID tenantId, UUID endpointId) {
        return jdbc.sql("select 1 from endpoints where id = ? and tenant_id = ?")
                .params(endpointId, tenantId)
                .query((rs, n) -> 1)
                .optional()
                .isPresent();
    }

    /**
     * Up to {@code limit} dead deliveries of an endpoint created at or after {@code since}, with an id after
     * {@code afterId}, by id. The {@code (endpoint_id, status, created_at)} index finds the rows; they are then
     * sorted by id, which the cursor needs (delivery ids aren't time-ordered).
     */
    public List<ReplayRow> deadSince(UUID tenantId, UUID endpointId, Instant since, UUID afterId, int limit) {
        return jdbc.sql(SELECT + """
                        where d.endpoint_id = ? and d.tenant_id = ? and d.status = 'dead' and d.created_at >= ?
                          and d.id > ?
                        order by d.id
                        limit ?
                        """)
                .params(endpointId, tenantId, java.sql.Timestamp.from(since), afterId, limit)
                .query(ReplayRepository::map)
                .list();
    }

    private static ReplayRow map(ResultSet rs, int n) throws SQLException {
        return new ReplayRow(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("app_id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("endpoint_id", UUID.class),
                rs.getString("status"),
                rs.getInt("replay_no"),
                rs.getInt("attempt_count"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getString("event_type"),
                rs.getString("payload"));
    }
}
