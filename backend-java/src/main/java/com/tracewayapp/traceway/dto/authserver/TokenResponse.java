package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.accounts.TokenSet;

/** What a grant was exchanged for. */
public record TokenResponse(
        @JsonProperty("access_token") String accessToken,
        @JsonProperty("refresh_token") String refreshToken,
        @JsonProperty("token_type") String tokenType,
        @JsonProperty("expires_in") int expiresIn,
        @OmitEmpty String email,
        @OmitEmpty String scope) {

    public static TokenResponse of(TokenSet tokens) {
        return new TokenResponse(tokens.accessToken(), tokens.refreshToken(), tokens.tokenType(), tokens.expiresIn(),
                tokens.email(), tokens.scope());
    }
}
