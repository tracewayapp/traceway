package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthController;
import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.Models.TokenSet;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.RefreshTokenRepository;
import com.tracewayapp.traceway.accounts.RefreshTokenRepository.RefreshToken;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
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
final class RefreshFlow {
    private RefreshFlow() {}

    static final Duration REUSE_GRACE = Duration.ofSeconds(30);

    private record Rotation(TokenSet tokens, Instant expiresAt) {}

    /** What each consumed token (by hash) was exchanged for, so a client that lost the answer can ask again. */
    private static final Map<String, Rotation> ROTATIONS = new ConcurrentHashMap<>();

    private sealed interface Outcome {
        record Rotated(TokenSet tokens) implements Outcome {}

        record Retried() implements Outcome {}

        record Replayed() implements Outcome {}
    }

    static TokenSet rotate(String presented) throws OAuthError {
        RefreshToken token = Db.main().withHandle(h -> RefreshTokenRepository.get().findByToken(h, presented)).orElse(null);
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

    private static Outcome consume(String presented, RefreshToken token) throws OAuthError {
        return Db.transaction(tx -> {
            if (RefreshTokenRepository.get().markUsedIfUnused(tx, presented, Instant.now()) == 0) {
                return classifyReuse(tx, presented);
            }
            User user = UserRepository.get().findById(tx, token.userId()).orElse(null);
            if (user == null) {
                throw new OAuthError(OAuthError.INVALID_GRANT);
            }
            return new Outcome.Rotated(AuthController.issueTokenSet(tx, user.id(), user.email(), token.clientId(), token.scope(), token.familyId()));
        });
    }

    private static Outcome classifyReuse(Handle tx, String presented) {
        RefreshToken current = RefreshTokenRepository.get().findByToken(tx, presented).orElse(null);
        boolean retry = current != null && !current.revoked() && current.usedAt() != null
                && Duration.between(current.usedAt(), Instant.now()).compareTo(REUSE_GRACE) <= 0;
        return retry ? new Outcome.Retried() : new Outcome.Replayed();
    }

    private static void remember(String presented, TokenSet tokens) {
        Instant now = Instant.now();
        ROTATIONS.values().removeIf(r -> now.isAfter(r.expiresAt()));
        ROTATIONS.put(AuthTokens.hash(presented), new Rotation(tokens, now.plus(REUSE_GRACE)));
    }

    private static TokenSet remembered(String presented) {
        Rotation r = ROTATIONS.get(AuthTokens.hash(presented));
        return r == null || Instant.now().isAfter(r.expiresAt()) ? null : r.tokens();
    }

    /** Logout: revokes the token's family; an unknown token is not reported. */
    static void revokeByToken(String presented) {
        RefreshToken token = Db.main().withHandle(h -> RefreshTokenRepository.get().findByToken(h, presented)).orElse(null);
        if (token != null) {
            Db.transaction(tx -> {
                RefreshTokenRepository.get().revokeFamily(tx, token.familyId());
                return null;
            });
        }
    }

    private static void revokeFamily(String familyId) {
        try {
            Db.transaction(tx -> {
                RefreshTokenRepository.get().revokeFamily(tx, familyId);
                return null;
            });
        } catch (JdbiException e) {
            Log.error("revoking refresh-token family " + familyId + " after reuse detection", e);
        }
    }
}
