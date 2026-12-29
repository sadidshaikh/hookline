package dev.hookline.api.auth;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import dev.hookline.api.auth.SessionRepository.ActiveSession;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseCookie;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Dashboard sessions (docs/08-dashboard.md §3.1, ADR-010): an API key is exchanged once for a random session id,
 * which the browser keeps in an {@code HttpOnly} cookie. Neither the key nor the session id is logged or stored;
 * the database holds only the id's SHA-256.
 *
 * <p>Lookups are cached for {@link SessionProperties#cacheTtl()}, unknown ids included (as empty), so random cookies
 * can't turn every request into a database query. The cache is per api instance: a sign-out is seen at once by the
 * instance that handled it and within {@code cacheTtl} by the others.
 */
@Service
public class Sessions {
    public static final String COOKIE = "hookline_session";

    private static final Logger log = LoggerFactory.getLogger(Sessions.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private final TenantCache tenants;
    private final SessionRepository repository;
    private final SessionProperties properties;
    private final LoadingCache<String, Optional<ActiveSession>> cache;
    private final Counter signedIn;
    private final Counter unknownKey;

    public Sessions(TenantCache tenants, SessionRepository repository, SessionProperties properties,
                    MeterRegistry meters) {
        this.tenants = tenants;
        this.repository = repository;
        this.properties = properties;
        this.cache = Caffeine.newBuilder()
                .maximumSize(100_000)
                .expireAfterWrite(properties.cacheTtl())
                .build(repository::findActive);
        this.signedIn = Counter.builder("hookline.session.signins").tag("result", "signed_in")
                .description("Dashboard sign-in attempts").register(meters);
        this.unknownKey = Counter.builder("hookline.session.signins").tag("result", "unknown_key")
                .description("Dashboard sign-in attempts").register(meters);
    }

    /**
     * Checks the API key and, if it belongs to a tenant, starts a session.
     *
     * @return the new session id (for the cookie only) and the session, or empty for an unknown key
     * @throws org.springframework.dao.DataAccessException if Postgres can't be reached
     */
    public Optional<NewSession> signIn(String apiKey) {
        Optional<Tenant> tenant = tenants.findByApiKeyHash(ApiKeys.hash(apiKey));
        if (tenant.isEmpty()) {
            unknownKey.increment();
            log.warn("Dashboard sign-in with an unknown API key");
            return Optional.empty();
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = BASE64URL.encodeToString(bytes);
        // Same hash as API keys: the id is 32 random bytes, so a fast unsalted hash is enough (see ApiKeys).
        String tokenHash = ApiKeys.hash(token);
        Instant expiresAt = Instant.now().plus(properties.lifetime());
        repository.insert(tokenHash, tenant.get().id(), expiresAt);
        ActiveSession session = new ActiveSession(tokenHash, tenant.get(), expiresAt);
        cache.put(tokenHash, Optional.of(session));
        signedIn.increment();
        log.info("Dashboard sign-in for tenant {}", tenant.get().id());
        return Optional.of(new NewSession(token, session));
    }

    /**
     * The live session for a cookie's session id, if any. A cached session is checked against its expiry too, so
     * the cache never extends a session past its lifetime.
     *
     * @throws org.springframework.dao.DataAccessException if the id is not cached and Postgres can't be reached
     */
    public Optional<ActiveSession> find(String token) {
        return cache.get(ApiKeys.hash(token)).filter(s -> s.expiresAt().isAfter(Instant.now()));
    }

    public void signOut(ActiveSession session) {
        repository.delete(session.tokenHash());
        cache.invalidate(session.tokenHash());
        log.info("Dashboard sign-out for tenant {}", session.tenant().id());
    }

    /** The cookie that carries a new session: unreadable by page scripts, never sent cross-site, gone at expiry. */
    public ResponseCookie cookie(NewSession created) {
        return base(created.token())
                .maxAge(Duration.between(Instant.now(), created.session().expiresAt()))
                .build();
    }

    /** A cookie that makes the browser delete its session cookie. */
    public ResponseCookie clearedCookie() {
        return base("").maxAge(0).build();
    }

    private ResponseCookie.ResponseCookieBuilder base(String value) {
        return ResponseCookie.from(COOKIE, value)
                .httpOnly(true)
                .secure(properties.secureCookie())
                .sameSite("Strict")
                .path("/");
    }

    /** Expired rows are never used (lookups check the expiry); this only keeps the table small. */
    @Scheduled(fixedDelay = 10, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
    void deleteExpired() {
        try {
            int deleted = repository.deleteExpired();
            if (deleted > 0) {
                log.info("Deleted {} expired dashboard sessions", deleted);
            }
        } catch (RuntimeException e) {
            log.warn("Could not delete expired dashboard sessions; will try again", e);
        }
    }

    /** A session that was just created. {@code token} is the raw id: it goes into the cookie and nowhere else. */
    public record NewSession(String token, ActiveSession session) {
        @Override
        public String toString() {
            return "NewSession[session=" + session + "]"; // never print the raw id
        }
    }
}
