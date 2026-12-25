package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.authserver.AgentConnection;
import com.tracewayapp.traceway.models.authserver.RefreshToken;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * A login opens a family; every refresh consumes the family's current token and adds the next one, so presenting a consumed
 * token again is how theft shows.
 */
@Repository
public class RefreshTokenRepository {
    private static final Duration USED_RETENTION = Duration.ofDays(30);

    private final JdbcClient jdbc;

    RefreshTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String token, String familyId, int userId, String clientId, String scope, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO refresh_tokens (token_hash, family_id, user_id, client_id, scope, revoked, used, expires_at, created_at)
                VALUES (:hash, :family, :user_id, :client_id, :scope, :revoked, :used, :expires_at, :created_at)""")
                .param("hash", AuthTokens.hash(token)).param("family", familyId).param("user_id", userId)
                .param("client_id", clientId).param("scope", scope).param("revoked", false).param("used", false)
                .param("expires_at", SqlTimes.fixedNano(expiresAt))
                .param("created_at", SqlTimes.fixedNano(Instant.now()))
                .update();
    }

    public Optional<RefreshToken> findByToken(String token) {
        return jdbc.sql("""
                SELECT family_id, user_id, client_id, scope, revoked, CAST(used_at AS TEXT) AS used_at,
                       CAST(expires_at AS TEXT) AS expires_at
                FROM refresh_tokens WHERE token_hash = :hash""")
                .param("hash", AuthTokens.hash(token)).query(RefreshToken.class).optional();
    }

    /** Consumes the token if it is neither used nor revoked; 0 means another request got there first. */
    public int markUsedIfUnused(String token, Instant usedAt) {
        return jdbc.sql("""
                UPDATE refresh_tokens SET used = :used, used_at = :used_at
                WHERE token_hash = :hash AND used = :active AND revoked = :active""")
                .param("used", true).param("used_at", SqlTimes.fixedNano(usedAt))
                .param("hash", AuthTokens.hash(token)).param("active", false).update();
    }

    public void revokeFamily(String familyId) {
        jdbc.sql("UPDATE refresh_tokens SET revoked = :revoked WHERE family_id = :family")
                .param("revoked", true).param("family", familyId).update();
    }

    /** One row per family whose current token can still be redeemed, the most recently refreshed first. */
    public List<AgentConnection> listActiveByUser(int userId, Instant now) {
        List<AgentConnection> rows = jdbc.sql("""
                SELECT rt.family_id AS id, rt.client_id, COALESCE(oc.name, '') AS client_name, rt.scope,
                       CAST(rt.created_at AS TEXT) AS last_active_at
                FROM refresh_tokens rt
                LEFT JOIN oauth_clients oc ON oc.id = rt.client_id
                WHERE rt.user_id = :user_id AND rt.revoked = :inactive AND rt.used = :inactive AND rt.expires_at > :now
                ORDER BY rt.created_at DESC""")
                .param("user_id", userId).param("inactive", false).param("now", SqlTimes.fixedNano(now))
                .query(AgentConnection.class).list();
        Set<String> families = new HashSet<>();
        List<AgentConnection> newestPerFamily = new ArrayList<>();
        for (AgentConnection row : rows) {
            if (families.add(row.id())) {
                newestPerFamily.add(row);
            }
        }
        return newestPerFamily;
    }

    /** Drops expired and revoked tokens, and used ones once a replay of them no longer matters. */
    public int pruneExpired(Instant now) {
        return jdbc.sql("""
                DELETE FROM refresh_tokens
                WHERE expires_at < :cutoff OR revoked = :revoked OR (used = :used AND used_at < :used_cutoff)""")
                .param("cutoff", SqlTimes.fixedNano(now)).param("revoked", true).param("used", true)
                .param("used_cutoff", SqlTimes.fixedNano(now.minus(USED_RETENTION))).update();
    }
}
