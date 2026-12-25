package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.security.Scopes;
import java.util.List;

/** The metadata of the authorization server (RFC 8414). */
public record AuthorizationServerResponse(
        @JsonProperty("authorization_endpoint") String authorizationEndpoint,
        @JsonProperty("code_challenge_methods_supported") List<String> codeChallengeMethods,
        @JsonProperty("device_authorization_endpoint") String deviceAuthorizationEndpoint,
        @JsonProperty("grant_types_supported") List<String> grantTypes,
        String issuer,
        @JsonProperty("registration_endpoint") String registrationEndpoint,
        @JsonProperty("response_types_supported") List<String> responseTypes,
        @JsonProperty("scopes_supported") List<String> scopes,
        @JsonProperty("token_endpoint") String tokenEndpoint,
        @JsonProperty("token_endpoint_auth_methods_supported") List<String> tokenEndpointAuthMethods) {

    public static AuthorizationServerResponse of(String issuer) {
        return new AuthorizationServerResponse(issuer + "/oauth/authorize", List.of("S256"),
                issuer + "/api/auth/device/authorize",
                List.of("authorization_code", "urn:ietf:params:oauth:grant-type:device_code", "refresh_token"), issuer,
                issuer + "/api/oauth/register", List.of("code"), List.of(Scopes.READ, Scopes.WRITE),
                issuer + "/api/auth/token", List.of("none"));
    }
}
