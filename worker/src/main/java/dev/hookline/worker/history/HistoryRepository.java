package dev.hookline.worker.history;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Idempotent batch writes of history rows (docs/04-data-model.md §2). Every statement can be repeated with the same
 * rows any number of times, in any order, and the table ends up the same: that is what lets the writer be
 * at-least-once and simple.
 */
@Repository
public class HistoryRepository {

    private static final String INSERT_EVENT = """
            insert into events (id, tenant_id, app_id, event_type, payload, idempotency_key, created_at)
            values (?, ?, ?, ?, ?, ?, ?)
            on conflict (id) do nothing
            """;

    /** Overwrites a row only with a change of higher precedence: (replay_no, succeeded, attempt_count). */
    private static final String UPSERT_DELIVERY = """
            insert into deliveries (id, tenant_id, app_id, event_id, endpoint_id, status, replay_no, attempt_count,
                                    last_status_code, last_error, dead_reason, next_attempt_at, created_at, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (id) do update set
              status = excluded.status, replay_no = excluded.replay_no, attempt_count = excluded.attempt_count,
              last_status_code = excluded.last_status_code, last_error = excluded.last_error,
              dead_reason = excluded.dead_reason, next_attempt_at = excluded.next_attempt_at,
              updated_at = excluded.updated_at
            where (deliveries.replay_no, (deliveries.status = 'succeeded')::int, deliveries.attempt_count)
                < (excluded.replay_no,  (excluded.status  = 'succeeded')::int, excluded.attempt_count)
            """;

    private static final String INSERT_ATTEMPT = """
            insert into attempts (id, tenant_id, delivery_id, endpoint_id, replay_no, attempt_no, outcome, status_code,
                                  latency_ms, error, response_snippet, started_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (id) do nothing
            """;

    /** A 410 Gone disables the endpoint (FR-12). Only an active endpoint changes: a manual disable keeps its reason. */
    private static final String DISABLE_GONE = """
            update endpoints set status = 'disabled', disabled_reason = 'gone', updated_at = now()
            where id = ? and status = 'active'
            """;

    private final JdbcTemplate jdbc;

    public HistoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertEvents(List<EventRow> rows) {
        batch(INSERT_EVENT, rows, (ps, r) -> {
            ps.setObject(1, r.id());
            ps.setObject(2, r.tenantId());
            ps.setObject(3, r.appId());
            ps.setString(4, r.eventType());
            ps.setString(5, r.payload());
            ps.setString(6, r.idempotencyKey());
            setTime(ps, 7, r.createdAt());
        });
    }

    public void upsertDeliveries(List<DeliveryRow> rows) {
        batch(UPSERT_DELIVERY, rows, (ps, r) -> {
            ps.setObject(1, r.id());
            ps.setObject(2, r.tenantId());
            ps.setObject(3, r.appId());
            ps.setObject(4, r.eventId());
            ps.setObject(5, r.endpointId());
            ps.setString(6, r.status());
            ps.setInt(7, r.replayNo());
            ps.setInt(8, r.attemptCount());
            ps.setObject(9, r.lastStatusCode(), Types.INTEGER);
            ps.setString(10, r.lastError());
            ps.setString(11, r.deadReason());
            setTime(ps, 12, r.nextAttemptAt());
            setTime(ps, 13, r.createdAt());
            setTime(ps, 14, r.updatedAt());
        });
    }

    public void insertAttempts(List<AttemptRow> rows) {
        batch(INSERT_ATTEMPT, rows, (ps, r) -> {
            ps.setObject(1, r.id());
            ps.setObject(2, r.tenantId());
            ps.setObject(3, r.deliveryId());
            ps.setObject(4, r.endpointId());
            ps.setInt(5, r.replayNo());
            ps.setInt(6, r.attemptNo());
            ps.setString(7, r.outcome());
            ps.setObject(8, r.statusCode(), Types.INTEGER);
            ps.setObject(9, r.latencyMs(), Types.INTEGER);
            ps.setString(10, r.error());
            ps.setString(11, r.responseSnippet());
            setTime(ps, 12, r.startedAt());
        });
    }

    public void disableGoneEndpoints(List<UUID> endpointIds) {
        batch(DISABLE_GONE, endpointIds, (ps, id) -> ps.setObject(1, id));
    }

    @FunctionalInterface
    private interface RowSetter<T> {
        void set(PreparedStatement ps, T row) throws SQLException;
    }

    /**
     * One JDBC batch for the whole list. With {@code reWriteBatchedInserts=true} the Postgres driver sends it as a few
     * multi-row statements instead of one round trip per row.
     */
    private <T> void batch(String sql, List<T> rows, RowSetter<T> setter) {
        jdbc.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                setter.set(ps, rows.get(i));
            }

            @Override
            public int getBatchSize() {
                return rows.size();
            }
        });
    }

    private static void setTime(PreparedStatement ps, int index, Instant value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
            ps.setObject(index, value.atOffset(ZoneOffset.UTC));
        }
    }
}
