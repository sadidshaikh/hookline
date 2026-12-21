package dev.hookline.api.web;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * The opaque pagination cursor: base64url of the last id on a page. Opaque so clients don't build cursors
 * themselves and the format can change later without breaking them.
 */
public final class Cursor {

    /** Sorts before every UUIDv7, so "no cursor" and "start from the beginning" are the same query. */
    public static final UUID START = new UUID(0, 0);

    private Cursor() {
    }

    public static String encode(UUID lastId) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(lastId.toString().getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * @throws InvalidCursorException if the value was not produced by {@link #encode}
     */
    public static UUID decode(String cursor) {
        if (cursor == null || cursor.isEmpty()) {
            return START;
        }
        try {
            return UUID.fromString(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException e) {
            throw new InvalidCursorException();
        }
    }

    public static class InvalidCursorException extends RuntimeException {
        public InvalidCursorException() {
            super("cursor is not valid; use nextCursor from a previous response");
        }
    }
}
