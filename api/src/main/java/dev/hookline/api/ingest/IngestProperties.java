package dev.hookline.api.ingest;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param maxPayloadBytes the whole request body limit (FR-4)
 * @param publishTimeout  how long a request waits for Kafka to confirm; keep it equal to the producer's
 *                        {@code delivery.timeout.ms} so the producer has given its final answer by then
 * @param pendingTtl      how long a PENDING idempotency key lives if the request dies before finishing
 * @param doneTtl         how long a completed idempotency key is remembered (FR-5: 24 h)
 */
@ConfigurationProperties("hookline.ingest")
public record IngestProperties(
        @DefaultValue("65536") int maxPayloadBytes,
        @DefaultValue("5s") Duration publishTimeout,
        @DefaultValue("60s") Duration pendingTtl,
        @DefaultValue("24h") Duration doneTtl) {
}
