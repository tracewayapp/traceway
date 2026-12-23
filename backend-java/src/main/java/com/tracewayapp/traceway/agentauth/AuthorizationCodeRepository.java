package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Optional;

/** {@code transactional.AuthorizationCodeRepository}: single-use codes of the authorization-code grant. */
interface AuthorizationCodeRepository {
    static AuthorizationCodeRepository get() {
        return Repositories.get(AuthorizationCodeRepository.class);
    }

    void create(Handle tx, String code, AuthorizationCode grant);

    Optional<AuthorizationCode> findByCode(Handle tx, String code);

    int delete(Handle tx, String code);

    int pruneExpired(Handle tx, Instant now);

    /** {@code models.AuthorizationCode}: what the code was approved for. */
    record AuthorizationCode(String clientId, int userId, String redirectUri, String codeChallenge, String scope,
                             Instant expiresAt) {}

    /** SQLite and PostgreSQL. */
    final class Sql implements AuthorizationCodeRepository {
        @Override
        public void create(Handle tx, String code, AuthorizationCode grant) {
            tx.createUpdate("""
                            INSERT INTO authorization_codes (code_hash, client_id, user_id, redirect_uri, code_challenge, scope, expires_at, created_at)
                            VALUES (:hash, :client_id, :user_id, :redirect_uri, :code_challenge, :scope, :expires_at, :created_at)""")
                    .bind("hash", AuthTokens.hash(code)).bind("client_id", grant.clientId()).bind("user_id", grant.userId())
                    .bind("redirect_uri", grant.redirectUri()).bind("code_challenge", grant.codeChallenge())
                    .bind("scope", grant.scope()).bind("expires_at", AuthTokens.formatTime(grant.expiresAt()))
                    .bind("created_at", AuthTokens.formatTime(Instant.now())).execute();
        }

        @Override
        public Optional<AuthorizationCode> findByCode(Handle tx, String code) {
            return tx.createQuery("""
                            SELECT client_id, user_id, redirect_uri, code_challenge, scope, CAST(expires_at AS TEXT) AS expires_at
                            FROM authorization_codes WHERE code_hash = :hash""")
                    .bind("hash", AuthTokens.hash(code)).mapTo(AuthorizationCode.class).findFirst();
        }

        @Override
        public int delete(Handle tx, String code) {
            return tx.createUpdate("DELETE FROM authorization_codes WHERE code_hash = :hash")
                    .bind("hash", AuthTokens.hash(code)).execute();
        }

        @Override
        public int pruneExpired(Handle tx, Instant now) {
            return tx.createUpdate("DELETE FROM authorization_codes WHERE expires_at < :cutoff")
                    .bind("cutoff", AuthTokens.formatTime(now)).execute();
        }
    }
}
