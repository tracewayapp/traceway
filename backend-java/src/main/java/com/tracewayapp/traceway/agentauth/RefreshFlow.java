package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthController;
import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.Models.TokenSet;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.RefreshTokenRepository.RefreshToken;
import com.tracewayapp.traceway.accounts.RefreshTokenRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.JdbiException;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code authserver/refresh.go}: rotating refresh tokens. Consuming the presented token and minting its successor
 * happen in one transaction; a token that was already consumed is either a retry within {@link #REUSE_GRACE}, which
 * gets the winner's answer again, or a replay, which revokes the family. The revocation runs in a transaction of its
 * own, since the answer is a 400 and the rotation's transaction has rolled back.
 */
@Singleton
final class RefreshFlow {
    static final Duration REUSE_GRACE = Duration.ofSeconds(30);

    private record Rotation(TokenSet tokens, Instant expiresAt) {}

    private final RefreshTokenRepository refreshTokenRepository;
    private final UserRepository userRepository;
    private final AuthController authController;
    private final Db db;
    /** What each consumed token (by hash) was exchanged for, so a client that lost the answer can ask again. */
    private final Map<String, Rotation> rotations = new ConcurrentHashMap<>();

    @Inject
    RefreshFlow(RefreshTokenRepository refreshTokenRepository, UserRepository userRepository, AuthController authController,
            Db db) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.userRepository = userRepository;
        this.authController = authController;
        this.db = db;
    }

    private sealed interface Outcome {
        record Rotated(TokenSet tokens) implements Outcome {}

        record Retried() implements Outcome {}

        record Replayed() implements Outcome {}
    }

    TokenSet rotate(String presented) throws OAuthError {
        RefreshToken token = db.main().withHandle(h -> refreshTokenRepository.findByToken(h, presented)).orElse(null);
        if (token == null) {
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        if (token.revoked()) {
            revokeFamily(token.familyId());
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        if (Instant.now().isAfter(token.expiresAt())) {
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        TokenSet tokens = switch (consume(presented, token)) {
            case Outcome.Rotated r -> {
                remember(presented, r.tokens());
                yield r.tokens();
            }
            case Outcome.Retried _ -> remembered(presented);
            case Outcome.Replayed _ -> {
                revokeFamily(token.familyId());
                yield null;
            }
        };
        if (tokens == null) {
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        return tokens;
    }

    private Outcome consume(String presented, RefreshToken token) throws OAuthError {
        return db.transaction(tx -> {
            if (refreshTokenRepository.markUsedIfUnused(tx, presented, Instant.now()) == 0) {
                return classifyReuse(tx, presented);
            }
            User user = userRepository.findById(tx, token.userId()).orElse(null);
            if (user == null) {
                throw new OAuthError(OAuthError.INVALID_GRANT);
            }
            return new Outcome.Rotated(authController.issueTokenSet(tx, user.id(), user.email(), token.clientId(), token.scope(),
                    token.familyId()));
        });
    }

    private Outcome classifyReuse(Handle tx, String presented) {
        RefreshToken current = refreshTokenRepository.findByToken(tx, presented).orElse(null);
        boolean retry = current != null && !current.revoked() && current.usedAt() != null
                && Duration.between(current.usedAt(), Instant.now()).compareTo(REUSE_GRACE) <= 0;
        return retry ? new Outcome.Retried() : new Outcome.Replayed();
    }

    private void remember(String presented, TokenSet tokens) {
        Instant now = Instant.now();
        rotations.values().removeIf(r -> now.isAfter(r.expiresAt()));
        rotations.put(AuthTokens.hash(presented), new Rotation(tokens, now.plus(REUSE_GRACE)));
    }

    private TokenSet remembered(String presented) {
        Rotation r = rotations.get(AuthTokens.hash(presented));
        return r == null || Instant.now().isAfter(r.expiresAt()) ? null : r.tokens();
    }

    /** Logout: revokes the token's family; an unknown token is not reported. */
    void revokeByToken(String presented) {
        RefreshToken token = db.main().withHandle(h -> refreshTokenRepository.findByToken(h, presented)).orElse(null);
        if (token != null) {
            db.transaction(tx -> {
                refreshTokenRepository.revokeFamily(tx, token.familyId());
                return null;
            });
        }
    }

    private void revokeFamily(String familyId) {
        try {
            db.transaction(tx -> {
                refreshTokenRepository.revokeFamily(tx, familyId);
                return null;
            });
        } catch (JdbiException e) {
            Log.error("revoking refresh-token family " + familyId + " after reuse detection", e);
        }
    }
}
