package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;

public record DenyAuthorizationRequest(@JsonProperty("client_id") String clientId,
        @JsonProperty("redirect_uri") String redirectUri,
        String state) {}
