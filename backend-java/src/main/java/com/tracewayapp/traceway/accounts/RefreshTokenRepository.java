package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@code transactional.RefreshTokenRepository}. A login opens a family; every refresh consumes the family's current
 * token and adds the next one, so presenting a consumed token again is how theft shows.
 */
public interface RefreshTokenRepository {
    static RefreshTokenRepository get() {
        return Repositories.get(RefreshTokenRepository.class);
    }

    void insert(Handle tx, String token, String familyId, int userId, String clientId, String scope, Instant expiresAt);

    Optional<RefreshToken> findByToken(Handle h, String token);

    /** Consumes the token if it is neither used nor revoked; 0 means another request got there first. */
    int markUsedIfUnused(Handle tx, String token, Instant usedAt);

    void revokeFamily(Handle tx, String familyId);

    /** One row per family whose current token can still be redeemed, the most recently refreshed first. */
    List<AgentConnection> listActiveByUser(Handle h, int userId, Instant now);

    /** Drops expired and revoked tokens, and used ones once a replay of them no longer matters. */
    int pruneExpired(Handle tx, Instant now);

    /** {@code models.RefreshToken}. */
    record RefreshToken(String familyId, int userId, String clientId, String scope, boolean revoked, Instant usedAt,
                        Instant expiresAt) {}

    /** {@code models.AgentConnection}: a coding agent, MCP client or CLI that can still refresh its access token. */
    record AgentConnection(String id, String clientId, String clientName, String scope, Instant lastActiveAt) {}

    /** SQLite and PostgreSQL. */
    final class Sql implements RefreshTokenRepository {
        private static final Duration USED_RETENTION = Duration.ofDays(30);

        @Override
        public void insert(Handle tx, String token, String familyId, int userId, String clientId, String scope, Instant expiresAt) {
            tx.createUpdate("""
                            INSERT INTO refresh_tokens (token_hash, family_id, user_id, client_id, scope, revoked, used, expires_at, created_at)
                            VALUES (:hash, :family, :user_id, :client_id, :scope, :revoked, :used, :expires_at, :created_at)""")
                    .bind("hash", AuthTokens.hash(token)).bind("family", familyId).bind("user_id", userId)
                    .bind("client_id", clientId).bind("scope", scope).bind("revoked", false).bind("used", false)
                    .bind("expires_at", AuthTokens.formatTime(expiresAt))
                    .bind("created_at", AuthTokens.formatTime(Instant.now()))
                    .execute();
        }

        @Override
        public Optional<RefreshToken> findByToken(Handle h, String token) {
            return h.createQuery("""
                            SELECT family_id, user_id, client_id, scope, revoked, CAST(used_at AS TEXT) AS used_at,
                                   CAST(expires_at AS TEXT) AS expires_at
                            FROM refresh_tokens WHERE token_hash = :hash""")
                    .bind("hash", AuthTokens.hash(token)).mapTo(RefreshToken.class).findFirst();
        }

        @Override
        public int markUsedIfUnused(Handle tx, String token, Instant usedAt) {
            return tx.createUpdate("""
                            UPDATE refresh_tokens SET used = :used, used_at = :used_at
                            WHERE token_hash = :hash AND used = :active AND revoked = :active""")
                    .bind("used", true).bind("used_at", AuthTokens.formatTime(usedAt))
                    .bind("hash", AuthTokens.hash(token)).bind("active", false).execute();
        }

        @Override
        public void revokeFamily(Handle tx, String familyId) {
            tx.createUpdate("UPDATE refresh_tokens SET revoked = :revoked WHERE family_id = :family")
                    .bind("revoked", true).bind("family", familyId).execute();
        }

        @Override
        public List<AgentConnection> listActiveByUser(Handle h, int userId, Instant now) {
            List<AgentConnection> rows = h.createQuery("""
                            SELECT rt.family_id AS id, rt.client_id, COALESCE(oc.name, '') AS client_name, rt.scope,
                                   CAST(rt.created_at AS TEXT) AS last_active_at
                            FROM refresh_tokens rt
                            LEFT JOIN oauth_clients oc ON oc.id = rt.client_id
                            WHERE rt.user_id = :user_id AND rt.revoked = :inactive AND rt.used = :inactive AND rt.expires_at > :now
                            ORDER BY rt.created_at DESC""")
                    .bind("user_id", userId).bind("inactive", false).bind("now", AuthTokens.formatTime(now))
                    .mapTo(AgentConnection.class).list();
            Set<String> families = new HashSet<>();
            List<AgentConnection> newestPerFamily = new ArrayList<>();
            for (AgentConnection row : rows) {
                if (families.add(row.id())) {
                    newestPerFamily.add(row);
                }
            }
            return newestPerFamily;
        }

        @Override
        public int pruneExpired(Handle tx, Instant now) {
            return tx.createUpdate("""
                            DELETE FROM refresh_tokens
                            WHERE expires_at < :cutoff OR revoked = :revoked OR (used = :used AND used_at < :used_cutoff)""")
                    .bind("cutoff", AuthTokens.formatTime(now)).bind("revoked", true).bind("used", true)
                    .bind("used_cutoff", AuthTokens.formatTime(now.minus(USED_RETENTION))).execute();
        }
    }
}
