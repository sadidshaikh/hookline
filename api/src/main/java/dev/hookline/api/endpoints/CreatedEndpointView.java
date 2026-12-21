package dev.hookline.api.endpoints;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The create response: the endpoint plus its signing secret, which is shown this once and never again. */
public record CreatedEndpointView(
        UUID id,
        String appUid,
        String url,
        List<String> eventTypes,
        int rateLimitPerSec,
        String status,
        String disabledReason,
        Instant createdAt,
        Instant updatedAt,
        String secret) {

    static CreatedEndpointView of(Endpoint e, String secret) {
        return new CreatedEndpointView(e.id(), e.appUid(), e.url(), e.eventTypes(), e.rateLimitPerSec(), e.status(),
                e.disabledReason(), e.createdAt(), e.updatedAt(), secret);
    }

    /** Keeps the secret out of logs if this object is ever logged. */
    @Override
    public String toString() {
        return "CreatedEndpointView[id=" + id + ", secret=redacted]";
    }
}
