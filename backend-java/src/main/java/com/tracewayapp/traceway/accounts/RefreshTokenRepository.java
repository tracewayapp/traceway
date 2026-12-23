package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;

/**
 * {@code transactional.RefreshTokenRepository}, the part account login needs (a scoped login opens a refresh
 * family). The agent-auth domain adds lookup, rotation and revocation.
 */
public interface RefreshTokenRepository {
    static RefreshTokenRepository get() {
        return Repositories.get(RefreshTokenRepository.class);
    }

    void insert(Handle tx, String token, String familyId, int userId, String clientId, String scope, Instant expiresAt);

    /** SQLite and PostgreSQL. */
    final class Sql implements RefreshTokenRepository {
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
    }
}
