package dev.hookline.worker.history;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code events}. */
public record EventRow(UUID id, UUID tenantId, UUID appId, String eventType, String payload, String idempotencyKey,
                       Instant createdAt) {
}
