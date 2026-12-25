package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;

/** The authorization request of a client, which the consent page passes on once the user agreed. */
public record ApproveAuthorizationRequest(
        @JsonProperty("client_id") String clientId,
        @JsonProperty("redirect_uri") String redirectUri,
        String state,
        @JsonProperty("code_challenge") String codeChallenge,
        @JsonProperty("code_challenge_method") String codeChallengeMethod,
        String resource,
        String scope) {}
