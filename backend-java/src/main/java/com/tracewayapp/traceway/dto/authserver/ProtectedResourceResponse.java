package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** The metadata of something that takes the tokens of the authorization server (RFC 9728). */
public record ProtectedResourceResponse(
        @JsonProperty("authorization_servers") List<String> authorizationServers,
        String resource,
        @JsonProperty("scopes_supported") List<String> scopes) {}
