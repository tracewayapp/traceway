package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.accounts.TokenSet;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.authserver.RefreshToken;
import com.tracewayapp.traceway.repositories.transactional.RefreshTokenRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.accounts.TokenIssuer;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Refresh tokens, which are good for one use: whoever presents one gets the next, and all that follow from one login are a
 * family. One that was used already is either sent again within {@link #REUSE_GRACE}, by a client that lost the answer and gets
 * it once more, or stolen, which revokes the family. That happens in a transaction of its own, since the answer is a refusal.
 */
@Service
class RefreshFlow {
    static final Duration REUSE_GRACE = Duration.ofSeconds(30);

    private record Rotation(TokenSet tokens, Instant expiresAt) {}

    private final RefreshTokenRepository refreshTokenRepository;
    private final UserRepository userRepository;
    private final TokenIssuer tokenIssuer;
    private final Db db;
    /** What each consumed token (by hash) was exchanged for, so a client that lost the answer can ask again. */
    private final Map<String, Rotation> rotations = new ConcurrentHashMap<>();

    RefreshFlow(RefreshTokenRepository refreshTokenRepository, UserRepository userRepository, TokenIssuer tokenIssuer,
            Db db) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.userRepository = userRepository;
        this.tokenIssuer = tokenIssuer;
        this.db = db;
    }

    private sealed interface Outcome {
        record Rotated(TokenSet tokens) implements Outcome {}

        record Retried() implements Outcome {}

        record Replayed() implements Outcome {}
    }

    public TokenSet rotate(String presented) throws OAuthError {
        RefreshToken token = refreshTokenRepository.findByToken(presented).orElse(null);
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
        return db.transaction(() -> {
            if (refreshTokenRepository.markUsedIfUnused(presented, Instant.now()) == 0) {
                return classifyReuse(presented);
            }
            User user = userRepository.findById(token.userId()).orElse(null);
            if (user == null) {
                throw new OAuthError(OAuthError.INVALID_GRANT);
            }
            return new Outcome.Rotated(tokenIssuer.issue(user, token.clientId(), token.scope(), token.familyId()));
        });
    }

    private Outcome classifyReuse(String presented) {
        RefreshToken current = refreshTokenRepository.findByToken(presented).orElse(null);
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

    private void revokeFamily(String familyId) {
        try {
            db.transaction(() -> {
                refreshTokenRepository.revokeFamily(familyId);
                return null;
            });
        } catch (DataAccessException e) {
            Log.error("revoking refresh-token family " + familyId + " after reuse detection", e);
        }
    }
}
