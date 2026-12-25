package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.setup.ActiveSetupToken;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Short-lived {@code tws_} tokens a coding agent sets a project up with. */
@Repository
public class SetupTokenRepository {
    private final JdbcClient jdbc;

    SetupTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void create(String id, String token, String prefix, int userId, int organizationId, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO setup_tokens (id, token_hash, prefix, user_id, organization_id, created_at, expires_at)
                VALUES (:id, :hash, :prefix, :user_id, :organization_id, :created_at, :expires_at)""")
                .param("id", id).param("hash", AuthTokens.hash(token)).param("prefix", prefix).param("user_id", userId)
                .param("organization_id", organizationId).param("created_at", SqlTimes.fixedNano(Instant.now()))
                .param("expires_at", SqlTimes.fixedNano(expiresAt)).update();
    }

    public void deleteByUserAndOrganization(int userId, int organizationId) {
        jdbc.sql("DELETE FROM setup_tokens WHERE user_id = :user_id AND organization_id = :org_id")
                .param("user_id", userId).param("org_id", organizationId).update();
    }

    /** Empty when unknown or expired, or when its user may no longer write in the organization. */
    public Optional<ActiveSetupToken> findActiveByToken(String token) {
        return jdbc.sql("""
                SELECT s.user_id, s.organization_id, u.email, CAST(s.expires_at AS TEXT) AS expires_at
                FROM setup_tokens s
                JOIN users u ON u.id = s.user_id
                JOIN organization_users ou
                    ON ou.user_id = s.user_id AND ou.organization_id = s.organization_id AND ou.role <> 'readonly'
                WHERE s.token_hash = :hash""")
                .param("hash", AuthTokens.hash(token)).query(ActiveSetupToken.class).optional()
                .filter(t -> !Instant.now().isAfter(t.expiresAt()));
    }

    public int pruneExpired(Instant now) {
        return jdbc.sql("DELETE FROM setup_tokens WHERE expires_at < :cutoff")
                .param("cutoff", SqlTimes.fixedNano(now)).update();
    }
}
