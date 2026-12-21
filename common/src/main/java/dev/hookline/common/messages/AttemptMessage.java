package dev.hookline.common.messages;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The record of one try, on {@code hookline.attempts}, keyed by {@code deliveryId}. It carries enough to
 * create or update the delivery row as well, because it may reach the history writer before the
 * delivery message does (docs/04-data-model.md §2).
 *
 * @param statusCode      {@code null} when there was no HTTP response
 * @param responseSnippet the first 256 bytes of the response body, or {@code null}
 * @param nextAttemptAt   when the next try is due, or {@code null} if there is none
 */
public record AttemptMessage(
        int v,
        UUID attemptId,
        UUID deliveryId,
        UUID eventId,
        UUID tenantId,
        UUID appId,
        UUID endpointId,
        Instant eventCreatedAt,
        int replayNo,
        int attemptNo,
        AttemptOutcome outcome,
        Integer statusCode,
        Integer latencyMs,
        String error,
        String responseSnippet,
        Instant startedAt,
        DeliveryStatus deliveryStatus,
        Instant nextAttemptAt,
        DeadReason deadReason) {

    public AttemptMessage {
        Messages.requireVersion(v);
        Objects.requireNonNull(attemptId, "attemptId");
        Objects.requireNonNull(deliveryId, "deliveryId");
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(appId, "appId");
        Objects.requireNonNull(endpointId, "endpointId");
        Objects.requireNonNull(eventCreatedAt, "eventCreatedAt");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(deliveryStatus, "deliveryStatus");
        if (attemptNo < 1) throw new IllegalArgumentException("attemptNo < 1");
    }
}
