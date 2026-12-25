package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;

/** The parameters of the token, device authorization and logout endpoints. Which ones count depends on the grant. */
public record TokenRequest(
        @JsonProperty("grant_type") String grantType,
        @JsonProperty("device_code") String deviceCode,
        @JsonProperty("refresh_token") String refreshToken,
        @JsonProperty("client_id") String clientId,
        String code,
        @JsonProperty("code_verifier") String codeVerifier,
        @JsonProperty("redirect_uri") String redirectUri,
        String resource) {
    public static final TokenRequest EMPTY = new TokenRequest("", "", "", "", "", "", "", "");

    /** Whether a client asks if somebody approved its login meanwhile. */
    public boolean pollsForDevice() {
        return grantType.equals("device_code") || grantType.equals("urn:ietf:params:oauth:grant-type:device_code");
    }
}
