package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Optional;

/** {@code transactional.SetupTokenRepository}: short-lived {@code tws_} tokens a coding agent sets a project up with. */
interface SetupTokenRepository {
    static SetupTokenRepository get() {
        return Repositories.get(SetupTokenRepository.class);
    }

    void create(Handle tx, String id, String token, String prefix, int userId, int organizationId, Instant expiresAt);

    void deleteByUserAndOrganization(Handle tx, int userId, int organizationId);

    /** Empty when unknown or expired, or when its user may no longer write in the organization. */
    Optional<ActiveSetupToken> findActiveByToken(Handle h, String token);

    int pruneExpired(Handle tx, Instant now);

    /** {@code shared.ActiveSetupToken}. */
    record ActiveSetupToken(int userId, int organizationId, String email, Instant expiresAt) {}

    /** SQLite and PostgreSQL. */
    final class Sql implements SetupTokenRepository {
        @Override
        public void create(Handle tx, String id, String token, String prefix, int userId, int organizationId, Instant expiresAt) {
            tx.createUpdate("""
                            INSERT INTO setup_tokens (id, token_hash, prefix, user_id, organization_id, created_at, expires_at)
                            VALUES (:id, :hash, :prefix, :user_id, :organization_id, :created_at, :expires_at)""")
                    .bind("id", id).bind("hash", AuthTokens.hash(token)).bind("prefix", prefix).bind("user_id", userId)
                    .bind("organization_id", organizationId).bind("created_at", AuthTokens.formatTime(Instant.now()))
                    .bind("expires_at", AuthTokens.formatTime(expiresAt)).execute();
        }

        @Override
        public void deleteByUserAndOrganization(Handle tx, int userId, int organizationId) {
            tx.createUpdate("DELETE FROM setup_tokens WHERE user_id = :user_id AND organization_id = :org_id")
                    .bind("user_id", userId).bind("org_id", organizationId).execute();
        }

        @Override
        public Optional<ActiveSetupToken> findActiveByToken(Handle h, String token) {
            return h.createQuery("""
                            SELECT s.user_id, s.organization_id, u.email, CAST(s.expires_at AS TEXT) AS expires_at
                            FROM setup_tokens s
                            JOIN users u ON u.id = s.user_id
                            JOIN organization_users ou
                                ON ou.user_id = s.user_id AND ou.organization_id = s.organization_id AND ou.role <> 'readonly'
                            WHERE s.token_hash = :hash""")
                    .bind("hash", AuthTokens.hash(token)).mapTo(ActiveSetupToken.class).findFirst()
                    .filter(t -> !Instant.now().isAfter(t.expiresAt()));
        }

        @Override
        public int pruneExpired(Handle tx, Instant now) {
            return tx.createUpdate("DELETE FROM setup_tokens WHERE expires_at < :cutoff")
                    .bind("cutoff", AuthTokens.formatTime(now)).execute();
        }
    }
}
