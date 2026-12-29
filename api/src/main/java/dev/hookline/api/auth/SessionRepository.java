package dev.hookline.api.auth;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Table {@code dashboard_sessions}. Sessions are found by the SHA-256 of their id; the id itself is never stored. */
@Repository
public class SessionRepository {
    private final JdbcClient jdbc;

    public SessionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String tokenHash, UUID tenantId, Instant expiresAt) {
        jdbc.sql("insert into dashboard_sessions (token_hash, tenant_id, expires_at) values (?, ?, ?)")
                .params(tokenHash, tenantId, Timestamp.from(expiresAt))
                .update();
    }

    /** The session and its tenant, if the session exists and has not expired. */
    public Optional<ActiveSession> findActive(String tokenHash) {
        return jdbc.sql("""
                        select s.token_hash, s.expires_at, t.id, t.name
                        from dashboard_sessions s join tenants t on t.id = s.tenant_id
                        where s.token_hash = ? and s.expires_at > now()
                        """)
                .param(tokenHash)
                .query((rs, n) -> new ActiveSession(rs.getString("token_hash"),
                        new Tenant(rs.getObject("id", UUID.class), rs.getString("name")),
                        rs.getTimestamp("expires_at").toInstant()))
                .optional();
    }

    public void delete(String tokenHash) {
        jdbc.sql("delete from dashboard_sessions where token_hash = ?").param(tokenHash).update();
    }

    /** @return how many expired sessions were deleted */
    public int deleteExpired() {
        return jdbc.sql("delete from dashboard_sessions where expires_at <= now()").update();
    }

    /** A signed-in dashboard session. {@code tokenHash} identifies it; the raw id stays in the browser's cookie. */
    public record ActiveSession(String tokenHash, Tenant tenant, Instant expiresAt) {
    }
}
