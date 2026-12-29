package dev.hookline.api.stats;

import dev.hookline.api.stats.StatsViews.FailingEndpoint;
import dev.hookline.api.stats.StatsViews.HourStats;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads {@code endpoint_stats_hourly}, the rollup the worker's history writer keeps (ADR-012). A window of {@code n}
 * hours is the current hour and the {@code n - 1} before it; the current hour is still filling up.
 */
@Repository
public class StatsRepository {
    /** Every hour of the window, joined to whatever counters exist for it. {@code %s}: the extra join condition. */
    private static final String SERIES = """
            with h as (
              select generate_series(date_trunc('hour', now(), 'UTC') - make_interval(hours => ? - 1),
                                     date_trunc('hour', now(), 'UTC'), interval '1 hour') as hour
            )
            select h.hour, coalesce(sum(s.succeeded), 0) as succeeded, coalesce(sum(s.failed), 0) as failed,
                   coalesce(sum(s.skipped), 0) as skipped, coalesce(sum(s.dead), 0) as dead
            from h left join endpoint_stats_hourly s on s.hour = h.hour and s.tenant_id = ? %s
            group by h.hour
            order by h.hour
            """;

    private final JdbcClient jdbc;

    public StatsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Uses the primary key {@code (endpoint_id, hour)}. */
    public List<HourStats> endpointSeries(UUID tenantId, UUID endpointId, int hours) {
        return jdbc.sql(SERIES.formatted("and s.endpoint_id = ?"))
                .params(hours, tenantId, endpointId).query(StatsRepository::hour).list();
    }

    /** Uses index {@code endpoint_stats_tenant_hour}. */
    public List<HourStats> tenantSeries(UUID tenantId, int hours) {
        return jdbc.sql(SERIES.formatted("")).params(hours, tenantId).query(StatsRepository::hour).list();
    }

    /** The endpoints with the most failed attempts in the window; only those with at least one. */
    public List<FailingEndpoint> topFailing(UUID tenantId, int hours, int limit) {
        return jdbc.sql("""
                        select s.endpoint_id, e.url, sum(s.failed) as failed, sum(s.succeeded) as succeeded
                        from endpoint_stats_hourly s
                        left join endpoints e on e.id = s.endpoint_id
                        where s.tenant_id = ? and s.hour >= date_trunc('hour', now(), 'UTC') - make_interval(hours => ? - 1)
                        group by s.endpoint_id, e.url
                        having sum(s.failed) > 0
                        order by sum(s.failed) desc, s.endpoint_id
                        limit ?
                        """)
                .params(tenantId, hours, limit)
                .query((rs, n) -> new FailingEndpoint(rs.getObject("endpoint_id", UUID.class), rs.getString("url"),
                        rs.getLong("failed"), rs.getLong("succeeded"),
                        StatsViews.rate(rs.getLong("succeeded"), rs.getLong("failed"))))
                .list();
    }

    public long disabledEndpoints(UUID tenantId) {
        return jdbc.sql("select count(*) from endpoints where tenant_id = ? and status = 'disabled'")
                .param(tenantId).query(Long.class).single();
    }

    private static HourStats hour(ResultSet rs, int n) throws SQLException {
        return new HourStats(rs.getObject("hour", OffsetDateTime.class).toInstant(), rs.getLong("succeeded"),
                rs.getLong("failed"), rs.getLong("skipped"), rs.getLong("dead"));
    }
}
