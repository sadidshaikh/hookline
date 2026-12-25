package dev.hookline.worker.history;

import java.time.Instant;
import java.util.UUID;

/**
 * One change to a row of {@code deliveries}. Changes arrive at least once and out of order, from two topics
 * ({@code deliveries} now, {@code attempts} from M5), so each carries a precedence key that decides which wins.
 */
public record DeliveryRow(
        UUID id,
        UUID tenantId,
        UUID appId,
        UUID eventId,
        UUID endpointId,
        String status,
        int replayNo,
        int attemptCount,
        Integer lastStatusCode,
        String lastError,
        String deadReason,
        Instant nextAttemptAt,
        Instant createdAt,
        Instant updatedAt) {

    /**
     * Precedence (docs/04-data-model.md §2): later replay cycle first; then a success beats any failure in the same
     * cycle; then the higher attempt count. The database applies exactly the same rule in its upsert.
     */
    public boolean outranks(DeliveryRow other) {
        if (replayNo != other.replayNo) {
            return replayNo > other.replayNo;
        }
        int succeeded = "succeeded".equals(status) ? 1 : 0;
        int otherSucceeded = "succeeded".equals(other.status) ? 1 : 0;
        if (succeeded != otherSucceeded) {
            return succeeded > otherSucceeded;
        }
        return attemptCount > other.attemptCount;
    }
}
