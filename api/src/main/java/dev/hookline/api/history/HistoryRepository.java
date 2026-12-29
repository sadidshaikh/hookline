package dev.hookline.api.history;

import dev.hookline.api.history.HistoryViews.AttemptView;
import dev.hookline.api.history.HistoryViews.DeliveryView;
import dev.hookline.api.history.HistoryViews.EventSummaryView;
import dev.hookline.api.history.HistoryViews.EventView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads the history tables the worker's history writer fills (docs/04-data-model.md). Every query includes
 * {@code tenant_id}, so another tenant's ids simply aren't found.
 *
 * <p>History is eventually consistent: a row appears once the history writer has written its batch (normally well
 * under a second; {@code hookline.history.lag.age} shows how far behind it is).
 */
@Repository
public class HistoryRepository {

    private final JdbcClient jdbc;

    public HistoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Filters for {@link #listEvents}; null fields don't filter. */
    public record EventFilter(String eventType, Instant after, Instant before) {
    }

    /**
     * Events of an app, newest first, using index {@code events_app_time (app_id, created_at desc, id desc)}.
     *
     * <p>Paging is keyset on {@code (created_at, id)}, not on the id alone like other lists: an event created with an
     * idempotency key has an id derived from the key, which is not time-ordered. The cursor still carries only the
     * last event's id; its {@code created_at} is looked up by primary key. Only the conditions that are set are
     * added to the SQL, so the planner sees a plain range scan on the index.
     *
     * @param afterEventId the last event of the previous page, or null for the first page
     */
    public List<EventSummaryView> listEvents(UUID tenantId, UUID appId, EventFilter filter, UUID afterEventId,
                                             int limit) {
        StringBuilder sql = new StringBuilder("""
                select id, event_type, idempotency_key, created_at
                from events
                where tenant_id = ? and app_id = ?
                """);
        List<Object> params = new ArrayList<>(List.of(tenantId, appId));
        if (filter.eventType() != null) {
            sql.append(" and event_type = ?");
            params.add(filter.eventType());
        }
        if (filter.after() != null) {
            sql.append(" and created_at >= ?");
            params.add(utc(filter.after()));
        }
        if (filter.before() != null) {
            sql.append(" and created_at < ?");
            params.add(utc(filter.before()));
        }
        if (afterEventId != null) {
            // A cursor naming an event this tenant can't see matches nothing, so the page is empty.
            sql.append(" and (created_at, id) < (select created_at, id from events where id = ? and tenant_id = ?)");
            params.add(afterEventId);
            params.add(tenantId);
        }
        sql.append(" order by created_at desc, id desc limit ?");
        params.add(limit);
        return jdbc.sql(sql.toString()).params(params).query((rs, n) -> new EventSummaryView(
                rs.getObject("id", UUID.class), rs.getString("event_type"), rs.getString("idempotency_key"),
                instant(rs, "created_at"))).list();
    }

    public Optional<EventView> findEvent(UUID tenantId, UUID eventId) {
        return jdbc.sql("""
                        select e.id, a.uid as app_uid, e.event_type, e.idempotency_key, e.payload, e.created_at
                        from events e
                        join applications a on a.id = e.app_id
                        where e.tenant_id = ? and e.id = ?
                        """)
                .params(tenantId, eventId)
                .query((rs, n) -> new EventView(rs.getObject("id", UUID.class), rs.getString("app_uid"),
                        rs.getString("event_type"), rs.getString("idempotency_key"), rs.getString("payload"),
                        instant(rs, "created_at")))
                .optional();
    }

    public boolean eventExists(UUID tenantId, UUID eventId) {
        return jdbc.sql("select exists (select 1 from events where tenant_id = ? and id = ?)")
                .params(tenantId, eventId).query(Boolean.class).single();
    }

    /**
     * One delivery per endpoint that matched when the event fanned out (a delivery's id is derived from event and
     * endpoint, and replays reuse it); index {@code deliveries_event}.
     */
    public List<DeliveryView> listDeliveries(UUID tenantId, UUID eventId) {
        return jdbc.sql(DELIVERY_SELECT + "where tenant_id = ? and event_id = ? order by endpoint_id")
                .params(tenantId, eventId).query(HistoryRepository::delivery).list();
    }

    /**
     * An endpoint's deliveries, newest first, keyset-paged on {@code (created_at, id)} like {@link #listEvents}
     * (delivery ids are derived from event and endpoint, so not time-ordered). Index
     * {@code deliveries_endpoint_time} without a status, {@code deliveries_endpoint_status} with one.
     *
     * @param status         null for all
     * @param afterDeliveryId the last delivery of the previous page, or null for the first page
     */
    public List<DeliveryView> listEndpointDeliveries(UUID tenantId, UUID endpointId, String status,
                                                     UUID afterDeliveryId, int limit) {
        StringBuilder sql = new StringBuilder(DELIVERY_SELECT + "where tenant_id = ? and endpoint_id = ?");
        List<Object> params = new ArrayList<>(List.of(tenantId, endpointId));
        if (status != null) {
            sql.append(" and status = ?");
            params.add(status);
        }
        if (afterDeliveryId != null) {
            sql.append(" and (created_at, id) < (select created_at, id from deliveries where id = ? and tenant_id = ?)");
            params.add(afterDeliveryId);
            params.add(tenantId);
        }
        sql.append(" order by created_at desc, id desc limit ?");
        params.add(limit);
        return jdbc.sql(sql.toString()).params(params).query(HistoryRepository::delivery).list();
    }

    public Optional<DeliveryView> findDelivery(UUID tenantId, UUID deliveryId) {
        return jdbc.sql(DELIVERY_SELECT + "where tenant_id = ? and id = ?")
                .params(tenantId, deliveryId).query(HistoryRepository::delivery).optional();
    }

    /**
     * All attempts of a delivery, oldest first; index {@code attempts_delivery}. Not paged: at most six per replay
     * cycle, and replays are started by hand.
     */
    public List<AttemptView> listAttempts(UUID tenantId, UUID deliveryId) {
        return jdbc.sql("""
                        select id, attempt_no, replay_no, outcome, status_code, latency_ms, error, response_snippet,
                               started_at
                        from attempts
                        where tenant_id = ? and delivery_id = ?
                        order by started_at, id
                        """)
                .params(tenantId, deliveryId)
                .query((rs, n) -> new AttemptView(rs.getObject("id", UUID.class), rs.getInt("attempt_no"),
                        rs.getInt("replay_no"), rs.getString("outcome"), rs.getObject("status_code", Integer.class),
                        rs.getObject("latency_ms", Integer.class), rs.getString("error"),
                        rs.getString("response_snippet"), instant(rs, "started_at")))
                .list();
    }

    private static final String DELIVERY_SELECT = """
            select id, event_id, endpoint_id, status, replay_no, attempt_count, last_status_code, last_error,
                   dead_reason, next_attempt_at, created_at, updated_at
            from deliveries
            """;

    private static DeliveryView delivery(ResultSet rs, int n) throws SQLException {
        return new DeliveryView(rs.getObject("id", UUID.class), rs.getObject("event_id", UUID.class),
                rs.getObject("endpoint_id", UUID.class), rs.getString("status"), rs.getInt("replay_no"),
                rs.getInt("attempt_count"), rs.getObject("last_status_code", Integer.class),
                rs.getString("last_error"), rs.getString("dead_reason"), instant(rs, "next_attempt_at"),
                instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
