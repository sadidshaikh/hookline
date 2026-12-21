package dev.hookline.api.auth;

import dev.hookline.api.web.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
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
 * Authenticates every {@code /v1/**} request by its {@code Authorization: Bearer <api key>} header and stores the
 * tenant as a request attribute for controllers ({@link CurrentTenant}). Anything else (actuator) is not filtered.
 *
 * <p>The raw key is hashed immediately and never logged or kept.
 */
@Component
public class ApiKeyFilter extends OncePerRequestFilter {

    public static final String TENANT_ATTRIBUTE = ApiKeyFilter.class.getName() + ".tenant";

    private static final Logger log = LoggerFactory.getLogger(ApiKeyFilter.class);
    private static final String BEARER = "Bearer ";

    private final TenantCache tenants;
    private final JsonMapper json;

    public ApiKeyFilter(TenantCache tenants, JsonMapper json) {
        this.tenants = tenants;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())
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
            write(response, HttpStatus.SERVICE_UNAVAILABLE,
                    Problems.of(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "Service unavailable", "Try again shortly"));
            return;
        }
        if (tenant.isEmpty()) {
            unauthorized(response, "Unknown API key");
            return;
        }
        request.setAttribute(TENANT_ATTRIBUTE, tenant.get());
        chain.doFilter(request, response);
    }

    private void unauthorized(HttpServletResponse response, String detail) throws IOException {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        write(response, HttpStatus.UNAUTHORIZED, Problems.of(HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized", detail));
    }

    private void write(HttpServletResponse response, HttpStatus status, ProblemDetail problem) throws IOException {
        if (status == HttpStatus.SERVICE_UNAVAILABLE) {
            response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), problem);
    }
}
