package dev.hookline.api.stats;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Response bodies of the stats routes (openapi schemas {@code EndpointStats}, {@code TenantStats}). */
public final class StatsViews {
    private StatsViews() {
    }

    /** One hour, starting at {@code hour} (UTC). Every hour of the window is present, zeros included. */
    public record HourStats(Instant hour, long succeeded, long failed, long skipped, long dead) {
    }

    /**
     * Sums over the window. {@code successRate} = succeeded ÷ (succeeded + failed), from 0 to 1; skipped attempts made
     * no call and are left out. Null when there was neither.
     */
    public record Totals(long succeeded, long failed, long skipped, long dead, Double successRate) {
        static Totals of(List<HourStats> hours) {
            long s = 0, f = 0, k = 0, d = 0;
            for (HourStats h : hours) {
                s += h.succeeded();
                f += h.failed();
                k += h.skipped();
                d += h.dead();
            }
            return new Totals(s, f, k, d, rate(s, f));
        }
    }

    public record EndpointStats(UUID endpointId, int hours, Totals totals, List<HourStats> series) {
    }

    /** An endpoint among the tenant's most-failing. {@code url} is null if the endpoint has since been deleted. */
    public record FailingEndpoint(UUID endpointId, String url, long failed, long succeeded, Double successRate) {
    }

    public record TenantStats(int hours, Totals totals, List<HourStats> series, List<FailingEndpoint> topFailing,
                              long disabledEndpoints) {
    }

    static Double rate(long succeeded, long failed) {
        return succeeded + failed == 0 ? null : (double) succeeded / (succeeded + failed);
    }
}
