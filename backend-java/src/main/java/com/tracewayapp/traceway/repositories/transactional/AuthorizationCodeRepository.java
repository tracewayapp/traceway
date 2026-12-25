package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.authserver.AuthorizationCode;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Single-use codes of the authorization-code grant. */
@Repository
public class AuthorizationCodeRepository {
    private final JdbcClient jdbc;

    AuthorizationCodeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void create(String code, AuthorizationCode grant) {
        jdbc.sql("""
                INSERT INTO authorization_codes (code_hash, client_id, user_id, redirect_uri, code_challenge, scope, expires_at, created_at)
                VALUES (:hash, :client_id, :user_id, :redirect_uri, :code_challenge, :scope, :expires_at, :created_at)""")
                .param("hash", AuthTokens.hash(code)).param("client_id", grant.clientId()).param("user_id", grant.userId())
                .param("redirect_uri", grant.redirectUri()).param("code_challenge", grant.codeChallenge())
                .param("scope", grant.scope()).param("expires_at", SqlTimes.fixedNano(grant.expiresAt()))
                .param("created_at", SqlTimes.fixedNano(Instant.now())).update();
    }

    public Optional<AuthorizationCode> findByCode(String code) {
        return jdbc.sql("""
                SELECT client_id, user_id, redirect_uri, code_challenge, scope, CAST(expires_at AS TEXT) AS expires_at
                FROM authorization_codes WHERE code_hash = :hash""")
                .param("hash", AuthTokens.hash(code)).query(AuthorizationCode.class).optional();
    }

    public int delete(String code) {
        return jdbc.sql("DELETE FROM authorization_codes WHERE code_hash = :hash")
                .param("hash", AuthTokens.hash(code)).update();
    }

    public int pruneExpired(Instant now) {
        return jdbc.sql("DELETE FROM authorization_codes WHERE expires_at < :cutoff")
                .param("cutoff", SqlTimes.fixedNano(now)).update();
    }
}
