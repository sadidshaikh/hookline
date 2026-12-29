package dev.hookline.api.stats;

import dev.hookline.api.auth.CurrentTenant;
import dev.hookline.api.auth.Tenant;
import dev.hookline.api.endpoints.EndpointService;
import dev.hookline.api.stats.StatsViews.EndpointStats;
import dev.hookline.api.stats.StatsViews.HourStats;
import dev.hookline.api.stats.StatsViews.TenantStats;
import dev.hookline.api.stats.StatsViews.Totals;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Delivery stats for the dashboard (docs/08-dashboard.md §3.3, openapi tag {@code Stats}). Counts lag the deliveries
 * by as much as the history writer does (normally well under a second). {@code hours}: 1 to 168, the 7-day history
 * retention.
 */
@RestController
public class StatsController {
    private static final int TOP_FAILING = 5;

    private final StatsRepository stats;
    private final EndpointService endpoints;

    public StatsController(StatsRepository stats, EndpointService endpoints) {
        this.stats = stats;
        this.endpoints = endpoints;
    }

    @GetMapping("/v1/endpoints/{endpointId}/stats")
    EndpointStats endpoint(@CurrentTenant Tenant tenant, @PathVariable UUID endpointId,
                           @RequestParam(defaultValue = "24") @Min(1) @Max(168) int hours) {
        endpoints.get(tenant, endpointId); // 404 for an unknown or another tenant's endpoint
        List<HourStats> series = stats.endpointSeries(tenant.id(), endpointId, hours);
        return new EndpointStats(endpointId, hours, Totals.of(series), series);
    }

    @GetMapping("/v1/stats")
    TenantStats tenant(@CurrentTenant Tenant tenant, @RequestParam(defaultValue = "24") @Min(1) @Max(168) int hours) {
        List<HourStats> series = stats.tenantSeries(tenant.id(), hours);
        return new TenantStats(hours, Totals.of(series), series, stats.topFailing(tenant.id(), hours, TOP_FAILING),
                stats.disabledEndpoints(tenant.id()));
    }
}
