package dev.hookline.common.signing;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs webhooks the Standard Webhooks way (docs/04-low-level-design.md §4.7):
 * {@code v1,<base64(HMAC-SHA256(key, id + "." + timestamp + "." + body))>}.
 *
 * <p>The timestamp is that of the attempt, not of the event, so every retry carries a fresh one and passes a
 * receiver's 5-minute freshness check. Stateless and thread-safe.
 */
public final class WebhookSigner {

    static final String VERSION_PREFIX = "v1,";
    private static final String ALGORITHM = "HmacSHA256";

    private WebhookSigner() {
    }

    /**
     * @param msgId            the {@code webhook-id} (Hookline's deliveryId)
     * @param timestampSeconds the {@code webhook-timestamp}, Unix seconds
     * @param body             the exact bytes sent as the request body
     * @return the {@code webhook-signature} header value
     */
    public static String sign(WebhookSecret secret, String msgId, long timestampSeconds, byte[] body) {
        return VERSION_PREFIX + Base64.getEncoder().encodeToString(hmac(secret, msgId, timestampSeconds, body));
    }

    static byte[] hmac(WebhookSecret secret, String msgId, long timestampSeconds, byte[] body) {
        Mac mac;
        try {
            // A new Mac per call: Mac is not thread-safe, and creating one is cheap next to an HTTP call.
            mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.key(), ALGORITHM));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is required by every Java platform", e);
        }
        mac.update((msgId + "." + timestampSeconds + ".").getBytes(StandardCharsets.UTF_8));
        return mac.doFinal(body);
    }
}
