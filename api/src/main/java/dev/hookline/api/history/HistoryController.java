package dev.hookline.api.history;

import dev.hookline.api.auth.CurrentTenant;
import dev.hookline.api.auth.Tenant;
import dev.hookline.api.history.HistoryRepository.EventFilter;
import dev.hookline.api.history.HistoryViews.AttemptView;
import dev.hookline.api.history.HistoryViews.DeliveryView;
import dev.hookline.api.history.HistoryViews.EventSummaryView;
import dev.hookline.api.history.HistoryViews.EventView;
import dev.hookline.api.web.Page;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** History API (FR-13, openapi tag {@code History}). */
@RestController
public class HistoryController {

    private final HistoryService history;

    public HistoryController(HistoryService history) {
        this.history = history;
    }

    @GetMapping("/v1/apps/{appUid}/events")
    Page<EventSummaryView> listEvents(
            @CurrentTenant Tenant tenant, @PathVariable String appUid,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime after,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime before,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        EventFilter filter = new EventFilter(eventType, after == null ? null : after.toInstant(),
                before == null ? null : before.toInstant());
        return history.listEvents(tenant, appUid, filter, cursor, limit);
    }

    @GetMapping("/v1/events/{eventId}")
    EventView getEvent(@CurrentTenant Tenant tenant, @PathVariable UUID eventId) {
        return history.getEvent(tenant, eventId);
    }

    @GetMapping("/v1/events/{eventId}/deliveries")
    Map<String, List<DeliveryView>> listDeliveries(@CurrentTenant Tenant tenant, @PathVariable UUID eventId) {
        return Map.of("data", history.listDeliveries(tenant, eventId));
    }

    @GetMapping("/v1/endpoints/{endpointId}/deliveries")
    Page<DeliveryView> listEndpointDeliveries(
            @CurrentTenant Tenant tenant, @PathVariable UUID endpointId,
            @RequestParam(required = false) @Pattern(regexp = "pending|retrying|succeeded|dead") String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return history.listEndpointDeliveries(tenant, endpointId, status, cursor, limit);
    }

    @GetMapping("/v1/deliveries/{deliveryId}")
    DeliveryView getDelivery(@CurrentTenant Tenant tenant, @PathVariable UUID deliveryId) {
        return history.getDelivery(tenant, deliveryId);
    }

    @GetMapping("/v1/deliveries/{deliveryId}/attempts")
    Map<String, List<AttemptView>> listAttempts(@CurrentTenant Tenant tenant, @PathVariable UUID deliveryId) {
        return Map.of("data", history.listAttempts(tenant, deliveryId));
    }
}
