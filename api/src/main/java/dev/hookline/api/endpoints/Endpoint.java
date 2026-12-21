package dev.hookline.api.endpoints;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** An endpoint row, with its app's uid. The signing secret is deliberately not part of it. */
public record Endpoint(
        UUID id,
        UUID tenantId,
        UUID appId,
        String appUid,
        String url,
        List<String> eventTypes,
        int rateLimitPerSec,
        String status,
        String disabledReason,
        Instant createdAt,
        Instant updatedAt) {
}
