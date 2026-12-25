package dev.hookline.worker.delivery;

import dev.hookline.common.messages.DeliveryMessage;
import dev.hookline.common.signing.WebhookHeaders;
import dev.hookline.common.signing.WebhookSecret;
import dev.hookline.common.signing.WebhookSigner;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the body and the Standard Webhooks headers of one try (docs/04-low-level-design.md §4.7).
 *
 * <p>{@code webhook-id} is the deliveryId, the same on every try and every replay, so a receiver can drop duplicates.
 * {@code webhook-timestamp} is new on every try, so receivers can reject anything older than 5 minutes and retries
 * still pass.
 */
public final class WebhookRequest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private WebhookRequest() {
    }

    /** {@code {"type": …, "timestamp": <event createdAt>, "data": <payload>}} */
    public static byte[] body(DeliveryMessage delivery) {
        ObjectNode body = JSON.createObjectNode();
        body.put("type", delivery.eventType());
        body.put("timestamp", delivery.eventCreatedAt().toString());
        body.set("data", delivery.payload());
        return JSON.writeValueAsBytes(body);
    }

    public static Map<String, String> headers(DeliveryMessage delivery, WebhookSecret secret, byte[] body,
                                              Instant now) {
        String id = delivery.deliveryId().toString();
        long timestamp = now.getEpochSecond();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(WebhookHeaders.ID, id);
        headers.put(WebhookHeaders.TIMESTAMP, Long.toString(timestamp));
        headers.put(WebhookHeaders.SIGNATURE, WebhookSigner.sign(secret, id, timestamp, body));
        return headers;
    }
}
