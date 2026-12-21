package dev.hookline.api.auth;

import java.util.UUID;

/** The tenant a request was authenticated as. */
public record Tenant(UUID id, String name) {
}
