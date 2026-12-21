package dev.hookline.api.endpoints;

import dev.hookline.api.apps.App;
import dev.hookline.api.apps.AppService;
import dev.hookline.api.auth.Tenant;
import dev.hookline.api.web.Cursor;
import dev.hookline.api.web.NotFoundException;
import dev.hookline.api.web.Page;
import dev.hookline.common.ids.Ids;
import dev.hookline.common.signing.WebhookSecret;
import dev.hookline.common.ssrf.UrlValidator;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class EndpointService {

    private final AppService apps;
    private final EndpointRepository endpoints;
    private final UrlValidator urlValidator;

    public EndpointService(AppService apps, EndpointRepository endpoints, UrlValidator urlValidator) {
        this.apps = apps;
        this.endpoints = endpoints;
        this.urlValidator = urlValidator;
    }

    /**
     * Creates an endpoint after the SSRF check (FR-16) and generates its signing secret. The secret is returned
     * here once; afterwards only the worker reads it, to sign.
     */
    public CreatedEndpointView create(Tenant tenant, String appUid, CreateEndpointRequest request) {
        App app = apps.get(tenant, appUid);
        String url = urlValidator.validate(request.url().strip()).toString();
        WebhookSecret secret = WebhookSecret.generate();
        int rateLimit = request.rateLimitPerSec() == null ? CreateEndpointRequest.DEFAULT_RATE_LIMIT : request.rateLimitPerSec();

        Endpoint endpoint = endpoints.create(Ids.newV7(), tenant.id(), app.id(), url,
                EventTypes.normalize(request.eventTypes()), rateLimit, secret.encoded());
        return CreatedEndpointView.of(endpoint, secret.encoded());
    }

    public EndpointView get(Tenant tenant, UUID id) {
        return EndpointView.of(find(tenant, id));
    }

    public Page<EndpointView> list(Tenant tenant, String appUid, String cursor, int limit) {
        App app = apps.get(tenant, appUid);
        return Page.of(endpoints.listByApp(tenant.id(), app.id(), Cursor.decode(cursor), limit + 1), limit,
                Endpoint::id, EndpointView::of);
    }

    /** A changed URL goes through the same SSRF check as a new one. */
    public EndpointView update(Tenant tenant, UUID id, UpdateEndpointRequest request) {
        String url = request.url() == null ? null : urlValidator.validate(request.url().strip()).toString();
        boolean updated = endpoints.update(tenant.id(), id, url,
                request.eventTypes() == null ? null : EventTypes.normalize(request.eventTypes()),
                request.rateLimitPerSec(), request.status());
        if (!updated) {
            throw notFound(id);
        }
        return get(tenant, id);
    }

    /**
     * Deletes the endpoint row. History (deliveries, attempts) keeps its endpoint id; deliveries still in flight
     * end as dead ({@code endpoint_deleted}) when the worker's endpoint cache no longer finds it.
     */
    public void delete(Tenant tenant, UUID id) {
        if (!endpoints.delete(tenant.id(), id)) {
            throw notFound(id);
        }
    }

    private Endpoint find(Tenant tenant, UUID id) {
        return endpoints.find(tenant.id(), id).orElseThrow(() -> notFound(id));
    }

    private static NotFoundException notFound(UUID id) {
        return new NotFoundException("Endpoint " + id);
    }
}
