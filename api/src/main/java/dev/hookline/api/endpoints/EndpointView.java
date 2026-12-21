package dev.hookline.api.endpoints;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** An endpoint as the API shows it (schema {@code Endpoint}). Never includes the secret. */
public record EndpointView(
        UUID id,
        String appUid,
        String url,
        List<String> eventTypes,
        int rateLimitPerSec,
        String status,
        String disabledReason,
        Instant createdAt,
        Instant updatedAt) {

    static EndpointView of(Endpoint e) {
        return new EndpointView(e.id(), e.appUid(), e.url(), e.eventTypes(), e.rateLimitPerSec(), e.status(),
                e.disabledReason(), e.createdAt(), e.updatedAt());
    }
}
