package dev.hookline.common.messages;

/** Bytes from Kafka could not be read as a message. Retrying will not help; the record is poison. */
public class MalformedMessageException extends RuntimeException {

    public MalformedMessageException(Class<?> type, Throwable cause) {
        super("Cannot read " + type.getSimpleName() + ": " + cause.getMessage(), cause);
    }
}
