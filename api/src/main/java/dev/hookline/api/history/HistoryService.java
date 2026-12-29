package dev.hookline.api.history;

import dev.hookline.api.apps.App;
import dev.hookline.api.apps.AppService;
import dev.hookline.api.auth.Tenant;
import dev.hookline.api.endpoints.EndpointService;
import dev.hookline.api.history.HistoryRepository.EventFilter;
import dev.hookline.api.history.HistoryViews.AttemptView;
import dev.hookline.api.history.HistoryViews.DeliveryView;
import dev.hookline.api.history.HistoryViews.EventSummaryView;
import dev.hookline.api.history.HistoryViews.EventView;
import dev.hookline.api.web.Cursor;
import dev.hookline.api.web.NotFoundException;
import dev.hookline.api.web.Page;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** FR-13: what happened to an event, its deliveries and their attempts. Read-only. */
@Service
public class HistoryService {

    private final AppService apps;
    private final EndpointService endpoints;
    private final HistoryRepository history;

    public HistoryService(AppService apps, EndpointService endpoints, HistoryRepository history) {
        this.apps = apps;
        this.endpoints = endpoints;
        this.history = history;
    }

    public Page<EventSummaryView> listEvents(Tenant tenant, String appUid, EventFilter filter, String cursor,
                                             int limit) {
        App app = apps.get(tenant, appUid);
        UUID after = cursor == null || cursor.isEmpty() ? null : Cursor.decode(cursor);
        return Page.of(history.listEvents(tenant.id(), app.id(), filter, after, limit + 1), limit,
                EventSummaryView::id, e -> e);
    }

    public EventView getEvent(Tenant tenant, UUID eventId) {
        return history.findEvent(tenant.id(), eventId).orElseThrow(() -> new NotFoundException("Event " + eventId));
    }

    /**
     * An event that matched no endpoint has no deliveries: that is an empty list, not 404. 404 only when the event
     * itself isn't known (yet: history is written a moment after ingest).
     */
    public List<DeliveryView> listDeliveries(Tenant tenant, UUID eventId) {
        List<DeliveryView> deliveries = history.listDeliveries(tenant.id(), eventId);
        if (deliveries.isEmpty() && !history.eventExists(tenant.id(), eventId)) {
            throw new NotFoundException("Event " + eventId);
        }
        return deliveries;
    }

    /** 404 for an unknown or another tenant's endpoint, also once it has been deleted. */
    public Page<DeliveryView> listEndpointDeliveries(Tenant tenant, UUID endpointId, String status, String cursor,
                                                     int limit) {
        endpoints.get(tenant, endpointId);
        UUID after = cursor == null || cursor.isEmpty() ? null : Cursor.decode(cursor);
        return Page.of(history.listEndpointDeliveries(tenant.id(), endpointId, status, after, limit + 1), limit,
                DeliveryView::id, d -> d);
    }

    public DeliveryView getDelivery(Tenant tenant, UUID deliveryId) {
        return history.findDelivery(tenant.id(), deliveryId)
                .orElseThrow(() -> new NotFoundException("Delivery " + deliveryId));
    }

    /** A delivery that hasn't been tried yet has no attempts: an empty list once the delivery itself is known. */
    public List<AttemptView> listAttempts(Tenant tenant, UUID deliveryId) {
        List<AttemptView> attempts = history.listAttempts(tenant.id(), deliveryId);
        if (attempts.isEmpty() && history.findDelivery(tenant.id(), deliveryId).isEmpty()) {
            throw new NotFoundException("Delivery " + deliveryId);
        }
        return attempts;
    }
}
