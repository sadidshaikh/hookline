package dev.hookline.common.ids;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Hookline's identifiers (docs/04-low-level-design.md §1).
 *
 * <ul>
 *   <li>Random ids ({@code eventId} without an idempotency key, {@code attemptId}) are UUIDv7: time-ordered, so
 *       B-tree inserts land at the end of the index instead of at random pages.</li>
 *   <li>Derived ids ({@code eventId} with a key, {@code deliveryId}) are UUIDv5 (name-based, SHA-1): the same
 *       inputs always give the same id, which is what makes re-processing and retried requests harmless.</li>
 * </ul>
 */
public final class Ids {

    /*
     * Namespaces for the name-based ids. One per kind of id, so an eventId and a deliveryId can never collide
     * even if their input bytes happened to match. NEVER change these: every stored derived id depends on them.
     */
    static final UUID EVENT_NAMESPACE = UUID.fromString("e00dccf5-68fd-4915-b8e4-834ac447fa6a");
    static final UUID DELIVERY_NAMESPACE = UUID.fromString("5d979073-0d20-424d-a10b-343c2af04d2a");

    private Ids() {
    }

    /** A new time-ordered id (RFC 9562 UUIDv7) for the current time. */
    public static UUID newV7() {
        return v7(System.currentTimeMillis());
    }

    /**
     * A UUIDv7 for the given time: 48 bits of Unix milliseconds, then version 7, then 74 random bits.
     * Ids made in the same millisecond are unique but not ordered among themselves; nothing in Hookline needs that.
     */
    static UUID v7(long epochMillis) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long msb = (epochMillis << 16)          // unix_ts_ms: top 48 bits
                | (7L << 12)                    // version 7
                | (random.nextLong() & 0x0FFFL);  // rand_a: 12 bits
        long lsb = (random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL)  // rand_b: 62 bits
                | 0x8000_0000_0000_0000L;       // variant 0b10
        return new UUID(msb, lsb);
    }

    /**
     * The eventId for a request that carried an idempotency key. The same {@code (tenantId, appId, key)} always
     * gives the same eventId, so a retry that slips past Redis still produces the same deliveries and webhook-ids.
     */
    public static UUID eventIdForKey(UUID tenantId, UUID appId, String idempotencyKey) {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        byte[] key = idempotencyKey.getBytes(StandardCharsets.UTF_8);
        // Two fixed-length ids first, the variable-length key last: no two different inputs give the same bytes.
        ByteBuffer name = ByteBuffer.allocate(32 + key.length);
        put(name, tenantId);
        put(name, appId);
        name.put(key);
        return v5(EVENT_NAMESPACE, name.array());
    }

    /**
     * The deliveryId of an event going to an endpoint. Re-processing the event gives the same id, and receivers
     * see it as {@code webhook-id}, which they use to drop duplicates.
     */
    public static UUID deliveryId(UUID eventId, UUID endpointId) {
        ByteBuffer name = ByteBuffer.allocate(32);
        put(name, eventId);
        put(name, endpointId);
        return v5(DELIVERY_NAMESPACE, name.array());
    }

    /** RFC 9562 UUIDv5: SHA-1 of namespace + name, with the version and variant bits set. */
    static UUID v5(UUID namespace, byte[] name) {
        MessageDigest sha1;
        try {
            sha1 = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is required by every Java platform", e);
        }
        sha1.update(ByteBuffer.allocate(16)
                .putLong(namespace.getMostSignificantBits())
                .putLong(namespace.getLeastSignificantBits())
                .array());
        byte[] hash = sha1.digest(name);
        hash[6] = (byte) ((hash[6] & 0x0F) | 0x50); // version 5
        hash[8] = (byte) ((hash[8] & 0x3F) | 0x80); // variant 0b10
        ByteBuffer bytes = ByteBuffer.wrap(hash, 0, 16);
        return new UUID(bytes.getLong(), bytes.getLong());
    }

    private static void put(ByteBuffer buffer, UUID id) {
        Objects.requireNonNull(id, "id");
        buffer.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }
}
