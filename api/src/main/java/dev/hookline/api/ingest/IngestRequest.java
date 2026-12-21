package dev.hookline.api.ingest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A validated "send event" body. Parsed by hand from the raw bytes (not with {@code @RequestBody}) because ingest
 * must enforce the size limit while reading, and needs the parsed payload as a tree to put in the Kafka message.
 *
 * @param idempotencyKey {@code null} when the client sent none
 */
public record IngestRequest(String eventType, JsonNode payload, String idempotencyKey) {

    static final Pattern EVENT_TYPE = Pattern.compile("^[a-z0-9_]+(\\.[a-z0-9_]+)*$");
    static final int MAX_EVENT_TYPE_LENGTH = 100;
    static final int MAX_IDEMPOTENCY_KEY_LENGTH = 200;

    /**
     * @throws IngestExceptions.InvalidEvent with the offending field
     */
    static IngestRequest parse(byte[] body, JsonMapper json) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (JacksonException e) {
            throw new IngestExceptions.InvalidEvent("", "The request body is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new IngestExceptions.InvalidEvent("", "The request body must be a JSON object");
        }

        JsonNode type = root.get("eventType");
        if (type == null || !type.isString()) {
            throw new IngestExceptions.InvalidEvent("eventType", "is required and must be a string");
        }
        String eventType = type.stringValue();
        if (eventType.length() > MAX_EVENT_TYPE_LENGTH || !EVENT_TYPE.matcher(eventType).matches()) {
            throw new IngestExceptions.InvalidEvent("eventType",
                    "must be dot-separated lower-case words, at most " + MAX_EVENT_TYPE_LENGTH + " characters");
        }

        JsonNode payload = root.get("payload");
        if (payload == null || !payload.isObject()) {
            throw new IngestExceptions.InvalidEvent("payload", "is required and must be a JSON object");
        }

        JsonNode keyNode = root.get("idempotencyKey");
        String key = null;
        if (keyNode != null && !keyNode.isNull()) {
            if (!keyNode.isString() || keyNode.stringValue().isEmpty()
                    || keyNode.stringValue().length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
                throw new IngestExceptions.InvalidEvent("idempotencyKey",
                        "must be a string of 1 to " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
            }
            key = keyNode.stringValue();
        }
        return new IngestRequest(eventType, payload, key);
    }

    /**
     * Fingerprint of what the event says, used to tell "same request again" (200) from "key reused for something
     * else" (422). It hashes the event type and the payload re-serialized compactly, so whitespace differences
     * don't matter; a different field order does count as a different body.
     */
    String bodyHash() {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update(eventType.getBytes(StandardCharsets.UTF_8));
            sha256.update((byte) '\n');
            return HexFormat.of().formatHex(sha256.digest(payload.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }
}
