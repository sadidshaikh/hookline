package dev.hookline.common.messages;

/** Shared constants and checks for the Kafka message format. */
public final class Messages {

    /**
     * Current message format version. Readers accept only versions they know; a reader that meets a newer
     * version fails loudly instead of silently dropping fields it does not understand.
     */
    public static final int VERSION = 1;

    private Messages() {
    }

    static void requireVersion(int v) {
        if (v != VERSION) {
            throw new UnsupportedMessageVersionException(v);
        }
    }
}
