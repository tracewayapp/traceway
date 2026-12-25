package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.models.accounts.TokenSet;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.RefreshTokenRepository;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.security.Scopes;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Signs in the CLI and MCP clients: a short-lived access token with a scope, and a refresh token to get the next one. */
@Service
public class TokenIssuer {
    private static final Duration ACCESS_TOKEN_LIFETIME = Duration.ofMinutes(15);
    private static final Duration REFRESH_TOKEN_LIFETIME = Duration.ofDays(90);

    private final RefreshTokenRepository refreshTokenRepository;
    private final Jwt jwt;

    TokenIssuer(RefreshTokenRepository refreshTokenRepository, Jwt jwt) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.jwt = jwt;
    }

    /** The tokens of a new login. */
    @Transactional
    public TokenSet issue(User user, String clientId, String scope) {
        return issue(user, clientId, scope, UUID.randomUUID().toString());
    }

    /** The next tokens of a login, whose refresh tokens are one family and are revoked together. */
    @Transactional
    public TokenSet issue(User user, String clientId, String scope, String familyId) {
        String granted = Scopes.WRITE.equals(scope) ? Scopes.WRITE : Scopes.READ;
        String accessToken = jwt.generateAccessToken(user.id(), user.email(), granted, clientId, ACCESS_TOKEN_LIFETIME);
        String refreshToken = AuthTokens.opaque("twr_");
        refreshTokenRepository.insert(refreshToken, familyId, user.id(), clientId, granted,
                Instant.now().plus(REFRESH_TOKEN_LIFETIME));
        return new TokenSet(accessToken, refreshToken, "Bearer", (int) ACCESS_TOKEN_LIFETIME.toSeconds(), user.email(), granted);
    }
}
