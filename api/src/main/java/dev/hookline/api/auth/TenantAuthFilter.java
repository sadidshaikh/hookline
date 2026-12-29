package dev.hookline.api.auth;

import dev.hookline.api.auth.SessionRepository.ActiveSession;
import dev.hookline.api.web.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authenticates every {@code /v1/**} request and stores the tenant as a request attribute for controllers
 * ({@link CurrentTenant}). Two ways in:
 *
 * <ol>
 *   <li><b>API key</b>, {@code Authorization: Bearer <key>}: machine clients. If the header is present it decides,
 *       even when a session cookie is sent too.</li>
 *   <li><b>Dashboard session</b>, cookie {@value Sessions#COOKIE} (docs/08-dashboard.md §3.1, ADR-010). A request
 *       that changes something must also carry {@value #CLIENT_HEADER}: {@value #CLIENT_VALUE}, which a page on
 *       another site can't add (CSRF).</li>
 * </ol>
 *
 * <p>Not filtered: anything outside {@code /v1/} (actuator), and sign-in itself ({@code POST /v1/session}), which
 * checks the key and the header in {@link SessionController}. Raw keys and session ids are hashed at once and never
 * logged.
 */
@Component
public class TenantAuthFilter extends OncePerRequestFilter {
    public static final String TENANT_ATTRIBUTE = TenantAuthFilter.class.getName() + ".tenant";
    /** Set only when the request was authenticated by a session (value: {@link ActiveSession}). */
    public static final String SESSION_ATTRIBUTE = TenantAuthFilter.class.getName() + ".session";
    public static final String CLIENT_HEADER = "X-Hookline-Client";
    public static final String CLIENT_VALUE = "dashboard";

    private static final Logger log = LoggerFactory.getLogger(TenantAuthFilter.class);
    private static final String BEARER = "Bearer ";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final TenantCache tenants;
    private final Sessions sessions;
    private final JsonMapper json;

    public TenantAuthFilter(TenantCache tenants, Sessions sessions, JsonMapper json) {
        this.tenants = tenants;
        this.sessions = sessions;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return !uri.startsWith("/v1/") || (uri.equals("/v1/session") && request.getMethod().equals("POST"));
    }

    /** Whether a cookie-authenticated request has the dashboard's header. Also used for sign-in. */
    static boolean hasClientHeader(HttpServletRequest request) {
        return CLIENT_VALUE.equals(request.getHeader(CLIENT_HEADER));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null) {
            authenticateByApiKey(header, request, response, chain);
            return;
        }
        String token = sessionCookie(request);
        if (token != null) {
            authenticateBySession(token, request, response, chain);
            return;
        }
        unauthorized(response, "Send your API key as: Authorization: Bearer <api key>, or sign in to the dashboard");
    }

    private void authenticateByApiKey(String header, HttpServletRequest request, HttpServletResponse response,
                                      FilterChain chain) throws IOException, ServletException {
        if (!header.regionMatches(true, 0, BEARER, 0, BEARER.length())
                || header.substring(BEARER.length()).isBlank()) {
            unauthorized(response, "Send your API key as: Authorization: Bearer <api key>");
            return;
        }
        Optional<Tenant> tenant;
        try {
            tenant = tenants.findByApiKeyHash(ApiKeys.hash(header.substring(BEARER.length()).trim()));
        } catch (DataAccessException e) {
            // Key not in the cache and Postgres is unreachable: we can't tell, so ask the client to retry.
            log.error("Tenant lookup failed", e);
            unavailable(response);
            return;
        }
        if (tenant.isEmpty()) {
            unauthorized(response, "Unknown API key");
            return;
        }
        request.setAttribute(TENANT_ATTRIBUTE, tenant.get());
        chain.doFilter(request, response);
    }

    private void authenticateBySession(String token, HttpServletRequest request, HttpServletResponse response,
                                       FilterChain chain) throws IOException, ServletException {
        Optional<ActiveSession> session;
        try {
            session = sessions.find(token);
        } catch (DataAccessException e) {
            log.error("Session lookup failed", e);
            unavailable(response);
            return;
        }
        if (session.isEmpty()) {
            // Expired, signed out, or never existed. Clear the cookie so the browser stops sending it.
            response.addHeader(HttpHeaders.SET_COOKIE, sessions.clearedCookie().toString());
            unauthorized(response, "Your dashboard session has expired or ended; sign in again");
            return;
        }
        // Checked after the lookup, so an expired session gets 401 (sign in again) rather than 403.
        if (!SAFE_METHODS.contains(request.getMethod()) && !hasClientHeader(request)) {
            forbiddenWithoutClientHeader(response, json);
            return;
        }
        request.setAttribute(TENANT_ATTRIBUTE, session.get().tenant());
        request.setAttribute(SESSION_ATTRIBUTE, session.get());
        chain.doFilter(request, response);
    }

    private static String sessionCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (cookie.getName().equals(Sessions.COOKIE) && !cookie.getValue().isBlank()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    static ProblemDetail missingClientHeader() {
        return Problems.of(HttpStatus.FORBIDDEN, "missing-client-header", "Forbidden",
                "Requests from the dashboard must send " + CLIENT_HEADER + ": " + CLIENT_VALUE);
    }

    private static void forbiddenWithoutClientHeader(HttpServletResponse response, JsonMapper json)
            throws IOException {
        write(response, HttpStatus.FORBIDDEN, missingClientHeader(), json);
    }

    private void unauthorized(HttpServletResponse response, String detail) throws IOException {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        write(response, HttpStatus.UNAUTHORIZED,
                Problems.of(HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized", detail), json);
    }

    private void unavailable(HttpServletResponse response) throws IOException {
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        write(response, HttpStatus.SERVICE_UNAVAILABLE,
                Problems.of(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "Service unavailable", "Try again shortly"),
                json);
    }

    private static void write(HttpServletResponse response, HttpStatus status, ProblemDetail problem, JsonMapper json)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), problem);
    }
}
