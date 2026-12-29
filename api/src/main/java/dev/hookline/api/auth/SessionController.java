package dev.hookline.api.auth;

import dev.hookline.api.auth.SessionRepository.ActiveSession;
import dev.hookline.api.auth.Sessions.NewSession;
import dev.hookline.api.web.NotFoundException;
import dev.hookline.api.web.Problems;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dashboard sign-in, current session and sign-out (docs/08-dashboard.md §3.1). Sign-in is the one {@code /v1} route
 * {@link TenantAuthFilter} lets through unauthenticated, so it checks the CSRF header itself.
 */
@RestController
@RequestMapping("/v1/session")
public class SessionController {
    private final Sessions sessions;

    public SessionController(Sessions sessions) {
        this.sessions = sessions;
    }

    @PostMapping
    ResponseEntity<?> signIn(HttpServletRequest request, @Valid @RequestBody SignInRequest body) {
        // Without this, a page on another site could sign the browser into the attacker's tenant (login CSRF).
        if (!TenantAuthFilter.hasClientHeader(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(TenantAuthFilter.missingClientHeader());
        }
        Optional<NewSession> created = sessions.signIn(body.apiKey().trim());
        if (created.isEmpty()) {
            ProblemDetail problem = Problems.of(HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized", "Unknown API key");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(problem);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, sessions.cookie(created.get()).toString())
                .body(SessionView.of(created.get().session()));
    }

    @GetMapping
    SessionView current(HttpServletRequest request) {
        return SessionView.of(session(request)
                .orElseThrow(() -> new NotFoundException("Session (this request used an API key)")));
    }

    @DeleteMapping
    ResponseEntity<Void> signOut(HttpServletRequest request) {
        session(request).ifPresent(sessions::signOut);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, sessions.clearedCookie().toString())
                .build();
    }

    private static Optional<ActiveSession> session(HttpServletRequest request) {
        return Optional.ofNullable((ActiveSession) request.getAttribute(TenantAuthFilter.SESSION_ATTRIBUTE));
    }

    record SignInRequest(@NotBlank String apiKey) {
        @Override
        public String toString() {
            return "SignInRequest[apiKey=<hidden>]"; // never print the key
        }
    }

    record SessionView(String tenantName, Instant expiresAt) {
        static SessionView of(ActiveSession session) {
            return new SessionView(session.tenant().name(), session.expiresAt());
        }
    }
}
