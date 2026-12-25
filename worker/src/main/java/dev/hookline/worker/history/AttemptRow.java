package dev.hookline.worker.history;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code attempts}. Never changes once written. */
public record AttemptRow(UUID id, UUID tenantId, UUID deliveryId, UUID endpointId, int replayNo, int attemptNo,
                         String outcome, Integer statusCode, Integer latencyMs, String error, String responseSnippet,
                         Instant startedAt) {
}
