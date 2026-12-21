package dev.hookline.common.messages;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Converts messages to and from the JSON bytes stored in Kafka. Thread-safe; share one instance.
 *
 * <p>Jackson 3 defaults suit the format: unknown fields are ignored (an older reader can read a newer
 * writer's message if the version is the same), {@code java.time} values are ISO-8601 strings, and a missing
 * value for a primitive field ({@code int}) is an error rather than a silent 0.
 */
public final class MessageCodec {

    private final JsonMapper mapper;

    public MessageCodec() {
        this(JsonMapper.builder().build());
    }

    public MessageCodec(JsonMapper mapper) {
        this.mapper = mapper;
    }

    public byte[] toBytes(Object message) {
        return mapper.writeValueAsBytes(message);
    }

    /**
     * Reads a message.
     *
     * @throws MalformedMessageException if the bytes are not a valid message of this type
     */
    public <T> T fromBytes(byte[] bytes, Class<T> type) {
        try {
            return mapper.readValue(bytes, type);
        } catch (JacksonException | IllegalArgumentException | NullPointerException e) {
            // Record constructors throw IAE/NPE for invalid content; Jackson may wrap them or not.
            throw new MalformedMessageException(type, e);
        }
    }

    public JsonMapper mapper() {
        return mapper;
    }
}
