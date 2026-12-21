package dev.hookline.common.messages;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * One accepted event, on {@code hookline.events}, keyed by {@code appId}.
 *
 * @param idempotencyKey the client's key, or {@code null} if none was sent
 */
public record EventMessage(
        int v,
        UUID eventId,
        UUID tenantId,
        UUID appId,
        String eventType,
        JsonNode payload,
        String idempotencyKey,
        Instant createdAt) {

    public EventMessage {
        Messages.requireVersion(v);
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(appId, "appId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
