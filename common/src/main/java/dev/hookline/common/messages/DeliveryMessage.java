package dev.hookline.common.messages;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * One event going to one endpoint, keyed by {@code endpointId}. The same shape travels on
 * {@code hookline.deliveries}, {@code hookline.retry.N}, {@code hookline.deferred} and {@code hookline.dlq}.
 * The payload travels with it so the worker never reads Postgres to deliver.
 *
 * @param attemptNo  the number this try will have; 1-based, never reset within a replay cycle
 * @param tier       how much of the retry budget is used: 0 = first try, 5 = last try
 * @param dueAt      epoch millis before which the try must not run; {@code null} on {@code hookline.deliveries}
 * @param deadReason set only on {@code hookline.dlq}
 */
public record DeliveryMessage(
        int v,
        UUID deliveryId,
        UUID eventId,
        UUID tenantId,
        UUID appId,
        UUID endpointId,
        String eventType,
        JsonNode payload,
        Instant eventCreatedAt,
        int replayNo,
        int attemptNo,
        int tier,
        Long dueAt,
        DeadReason deadReason) {

    public DeliveryMessage {
        Messages.requireVersion(v);
        Objects.requireNonNull(deliveryId, "deliveryId");
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(appId, "appId");
        Objects.requireNonNull(endpointId, "endpointId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(eventCreatedAt, "eventCreatedAt");
        if (replayNo < 0) throw new IllegalArgumentException("replayNo < 0");
        if (attemptNo < 1) throw new IllegalArgumentException("attemptNo < 1");
        if (tier < 0 || tier > 5) throw new IllegalArgumentException("tier must be 0..5");
    }
}
