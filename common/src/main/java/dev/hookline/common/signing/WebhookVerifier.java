package dev.hookline.common.signing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;

/**
 * Verifies a signed webhook, as a receiver would. {@code mock-receiver} uses it on every request, which proves
 * signing end to end.
 *
 * <ul>
 *   <li>The timestamp must be within the tolerance (default 5 minutes) of now, in either direction:
 *       a captured request cannot be replayed later.</li>
 *   <li>The header may hold several space-separated signatures (e.g. during secret rotation); one match is
 *       enough. Entries with an unknown version are ignored.</li>
 *   <li>Signatures are compared with {@link MessageDigest#isEqual}, which takes the same time whether the first
 *       or the last byte differs, so response timing reveals nothing about the expected signature.</li>
 * </ul>
 */
public final class WebhookVerifier {

    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);

    private final Clock clock;
    private final Duration tolerance;

    public WebhookVerifier() {
        this(Clock.systemUTC(), DEFAULT_TOLERANCE);
    }

    public WebhookVerifier(Clock clock, Duration tolerance) {
        this.clock = clock;
        this.tolerance = tolerance;
    }

    /**
     * @throws WebhookVerificationException if any header is missing or malformed, the timestamp is outside the
     *                                      tolerance, or no signature matches
     */
    public void verify(WebhookSecret secret, String msgId, String timestamp, String signatureHeader, byte[] body) {
        if (isBlank(msgId) || isBlank(timestamp) || isBlank(signatureHeader)) {
            throw new WebhookVerificationException("Missing webhook-id, webhook-timestamp or webhook-signature");
        }
        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException e) {
            throw new WebhookVerificationException("webhook-timestamp is not a number");
        }
        long nowSeconds = clock.instant().getEpochSecond();
        if (Math.abs(nowSeconds - timestampSeconds) > tolerance.toSeconds()) {
            throw new WebhookVerificationException("webhook-timestamp is outside the allowed window");
        }

        byte[] expected = WebhookSigner.hmac(secret, msgId, timestampSeconds, body);
        for (String entry : signatureHeader.trim().split(" +")) {
            if (!entry.startsWith(WebhookSigner.VERSION_PREFIX)) {
                continue;
            }
            byte[] given;
            try {
                given = Base64.getDecoder().decode(
                        entry.substring(WebhookSigner.VERSION_PREFIX.length()).getBytes(StandardCharsets.US_ASCII));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (MessageDigest.isEqual(expected, given)) {
                return;
            }
        }
        throw new WebhookVerificationException("No matching signature");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
