package dev.hookline.api.apps;

import java.time.Instant;
import java.util.UUID;

/** An application row. {@code uid} is chosen by the tenant and unique within the tenant. */
public record App(UUID id, UUID tenantId, String uid, String name, Instant createdAt) {
}
