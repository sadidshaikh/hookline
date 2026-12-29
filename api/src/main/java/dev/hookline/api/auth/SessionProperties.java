package dev.hookline.api.auth;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Dashboard sessions (docs/08-dashboard.md §3.1, ADR-010).
 *
 * @param lifetime     how long a session lasts after sign-in; fixed, not renewed by use
 * @param secureCookie send the cookie only over https; off only in the {@code local} profile, which runs on http
 * @param cacheTtl     how long an api instance trusts its cached lookup of a session id: a sign-out on another
 *                     instance takes up to this long to be seen here
 */
@ConfigurationProperties("hookline.session")
public record SessionProperties(
        @DefaultValue("8h") Duration lifetime,
        @DefaultValue("true") boolean secureCookie,
        @DefaultValue("30s") Duration cacheTtl) {
}
