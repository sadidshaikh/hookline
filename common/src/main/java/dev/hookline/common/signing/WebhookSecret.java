package dev.hookline.common.signing;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * An endpoint's signing secret: {@code whsec_} + base64 of 32 random bytes. The HMAC key is the decoded bytes.
 * {@link #toString()} never reveals the value, so a secret cannot leak through a log line by accident.
 */
public final class WebhookSecret {

    public static final String PREFIX = "whsec_";
    private static final int GENERATED_KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] key;

    private WebhookSecret(byte[] key) {
        this.key = key;
    }

    /** A new random secret. */
    public static WebhookSecret generate() {
        byte[] key = new byte[GENERATED_KEY_BYTES];
        RANDOM.nextBytes(key);
        return new WebhookSecret(key);
    }

    /**
     * Parses {@code whsec_<base64>}. The prefix is optional, as in the Standard Webhooks libraries.
     *
     * @throws IllegalArgumentException if the value is not valid base64 or decodes to nothing
     */
    public static WebhookSecret parse(String value) {
        Objects.requireNonNull(value, "secret");
        String encoded = value.startsWith(PREFIX) ? value.substring(PREFIX.length()) : value;
        byte[] key;
        try {
            key = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Webhook secret is not valid base64");
        }
        if (key.length == 0) {
            throw new IllegalArgumentException("Webhook secret is empty");
        }
        return new WebhookSecret(key);
    }

    /** The stored form, {@code whsec_<base64>}. Only for writing to the database and showing to the tenant once. */
    public String encoded() {
        return PREFIX + Base64.getEncoder().encodeToString(key);
    }

    byte[] key() {
        return key.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof WebhookSecret other && Arrays.equals(key, other.key);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(key);
    }

    @Override
    public String toString() {
        return "WebhookSecret[redacted]";
    }
}
