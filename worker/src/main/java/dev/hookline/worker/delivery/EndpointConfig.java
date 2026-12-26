package dev.hookline.worker.delivery;

import dev.hookline.common.signing.WebhookSecret;
import java.net.URI;
import java.util.UUID;

/** What delivery needs to know about an endpoint. {@code toString} never prints the secret (WebhookSecret redacts). */
public record EndpointConfig(UUID id, URI url, WebhookSecret secret, boolean active, int rateLimitPerSec) {
}
