package dev.hookline.worker.history;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code attempts}. Never changes once written. {@code statsClass} and {@code madeDead} are not stored in
 * the row: they say what the attempt adds to {@code endpoint_stats_hourly} when it is first inserted.
 *
 * @param madeDead this attempt ended its delivery as {@code dead}
 */
public record AttemptRow(UUID id, UUID tenantId, UUID deliveryId, UUID endpointId, int replayNo, int attemptNo,
                         String outcome, Integer statusCode, Integer latencyMs, String error, String responseSnippet,
                         Instant startedAt, StatsClass statsClass, boolean madeDead) {
}
