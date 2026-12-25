package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.dto.authserver.TokenRequest;
import com.tracewayapp.traceway.models.accounts.TokenSet;
import com.tracewayapp.traceway.models.authserver.AgentConnection;
import com.tracewayapp.traceway.repositories.transactional.RefreshTokenRepository;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Hands out the tokens of clients that act for a user, each grant by its flow, and takes them back. */
@Service
public class TokenService {
    private final DeviceFlow deviceFlow;
    private final RefreshFlow refreshFlow;
    private final AuthorizationFlow authorizationFlow;
    private final RefreshTokenRepository refreshTokenRepository;

    TokenService(DeviceFlow deviceFlow, RefreshFlow refreshFlow, AuthorizationFlow authorizationFlow,
            RefreshTokenRepository refreshTokenRepository) {
        this.deviceFlow = deviceFlow;
        this.refreshFlow = refreshFlow;
        this.authorizationFlow = authorizationFlow;
        this.refreshTokenRepository = refreshTokenRepository;
    }

    /** @param origin where the request came in */
    public TokenSet grant(TokenRequest request, String origin) throws OAuthError {
        if (request.pollsForDevice()) {
            return deviceFlow.poll(request.deviceCode());
        }
        return switch (request.grantType()) {
            case "refresh_token" -> refreshFlow.rotate(request.refreshToken());
            case "authorization_code" -> authorizationFlow.redeem(request, origin);
            default -> throw new OAuthError(OAuthError.UNSUPPORTED_GRANT_TYPE);
        };
    }

    /** Ends the login that a refresh token belongs to. An unknown one is not reported. */
    @Transactional
    public void revoke(String refreshToken) {
        refreshTokenRepository.findByToken(refreshToken)
                .ifPresent(token -> refreshTokenRepository.revokeFamily(token.familyId()));
    }

    /** The logins of a user that can still be renewed. */
    public List<AgentConnection> connections(int userId) {
        return refreshTokenRepository.listActiveByUser(userId, Instant.now());
    }
}
