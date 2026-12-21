package dev.hookline.api.config;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * SSRF settings (docs/04-low-level-design.md §4.8). Production: both off. Local and benchmark runs turn on
 * {@code allow-http} and allow-list the mock-receiver hosts.
 */
@ConfigurationProperties("hookline.ssrf")
public record SsrfProperties(boolean allowHttp, Set<String> allowedHosts) {

    public SsrfProperties {
        allowedHosts = allowedHosts == null ? Set.of() : Set.copyOf(allowedHosts);
    }
}
