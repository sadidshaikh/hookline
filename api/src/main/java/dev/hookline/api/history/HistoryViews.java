package dev.hookline.api.history;

import com.fasterxml.jackson.annotation.JsonRawValue;
import java.time.Instant;
import java.util.UUID;

/** Response shapes of the history API (FR-13, openapi schemas {@code EventSummary}, {@code Event}, {@code Delivery}, {@code Attempt}). */
public final class HistoryViews {

    private HistoryViews() {
    }

    public record EventSummaryView(UUID id, String eventType, String idempotencyKey, Instant createdAt) {
    }

    /**
     * {@code payload} is the JSON exactly as the tenant sent it (validated as a JSON object at ingest and stored as
     * text), so it is written into the response as raw JSON instead of being parsed and serialised again.
     */
    public record EventView(UUID id, String appUid, String eventType, String idempotencyKey,
                            @JsonRawValue String payload, Instant createdAt) {
    }

    /** {@code id} is also the {@code webhook-id} header the receiver sees. */
    public record DeliveryView(UUID id, UUID eventId, UUID endpointId, String status, int replayNo, int attemptCount,
                               Integer lastStatusCode, String lastError, String deadReason, Instant nextAttemptAt,
                               Instant createdAt, Instant updatedAt) {
    }

    public record AttemptView(UUID id, int attemptNo, int replayNo, String outcome, Integer statusCode,
                              Integer latencyMs, String error, String responseSnippet, Instant startedAt) {
    }
}
