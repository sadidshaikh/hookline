package dev.hookline.api.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TenantRepository {

    private final JdbcClient jdbc;

    public TenantRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Tenant> findByApiKeyHash(String apiKeyHash) {
        return jdbc.sql("select id, name from tenants where api_key_hash = ?")
                .param(apiKeyHash)
                .query((rs, n) -> new Tenant(rs.getObject("id", UUID.class), rs.getString("name")))
                .optional();
    }
}
