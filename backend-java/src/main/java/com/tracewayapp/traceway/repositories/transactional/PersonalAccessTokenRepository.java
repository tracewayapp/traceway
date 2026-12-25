package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.accounts.ActivePat;
import com.tracewayapp.traceway.models.accounts.PersonalAccessToken;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The tokens people make for scripts and agents, of which only the hash is stored. SQLite and PostgreSQL. */
@Repository
public class PersonalAccessTokenRepository {
    private final JdbcClient jdbc;

    PersonalAccessTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void create(int userId, String token, PersonalAccessToken described) {
        jdbc.sql("""
                        INSERT INTO personal_access_tokens (id, token_hash, prefix, user_id, name, scope, revoked, expires_at,
                            created_at)
                        VALUES (:id, :hash, :prefix, :user_id, :name, :scope, :revoked, :expires_at, :created_at)""")
                .param("id", described.id()).param("hash", AuthTokens.hash(token)).param("prefix", described.prefix())
                .param("user_id", userId).param("name", described.name()).param("scope", described.scope())
                .param("revoked", false)
                .param("expires_at", described.expiresAt() == null ? null : SqlTimes.fixedNano(described.expiresAt()))
                .param("created_at", SqlTimes.fixedNano(described.createdAt()))
                .update();
    }

    /** The token, unless it was revoked or has expired. */
    public Optional<ActivePat> findActiveByToken(String token) {
        return jdbc.sql("""
                        SELECT p.id, p.user_id, u.email, p.scope, CAST(p.last_used_at AS TEXT) AS last_used_at
                        FROM personal_access_tokens p
                        JOIN users u ON u.id = p.user_id
                        WHERE p.token_hash = :hash AND p.revoked = :revoked
                        AND (p.expires_at IS NULL OR p.expires_at >= :now)""")
                .param("hash", AuthTokens.hash(token)).param("revoked", false).param("now", SqlTimes.fixedNano(Instant.now()))
                .query(ActivePat.class).optional();
    }

    public List<PersonalAccessToken> listByUser(int userId) {
        return jdbc.sql("""
                        SELECT id, prefix, name, scope, CAST(last_used_at AS TEXT) AS last_used_at,
                               CAST(expires_at AS TEXT) AS expires_at, CAST(created_at AS TEXT) AS created_at
                        FROM personal_access_tokens
                        WHERE user_id = :user_id AND revoked = :revoked
                        ORDER BY created_at DESC""")
                .param("user_id", userId).param("revoked", false).query(PersonalAccessToken.class).list();
    }

    /** False when the user has no such token, or revoked it before. */
    public boolean revoke(String id, int userId) {
        return jdbc.sql("""
                        UPDATE personal_access_tokens SET revoked = :revoked
                        WHERE id = :id AND user_id = :user_id AND revoked = :active""")
                .param("revoked", true).param("id", id).param("user_id", userId).param("active", false).update() > 0;
    }

    public int pruneExpired(Instant now) {
        return jdbc.sql("""
                        DELETE FROM personal_access_tokens
                        WHERE revoked = :revoked OR (expires_at IS NOT NULL AND expires_at < :cutoff)""")
                .param("revoked", true).param("cutoff", SqlTimes.fixedNano(now)).update();
    }

    public void touchLastUsed(String id, Instant usedAt) {
        jdbc.sql("UPDATE personal_access_tokens SET last_used_at = :used WHERE id = :id")
                .param("used", SqlTimes.fixedNano(usedAt)).param("id", id).update();
    }
}
