package com.tracewayapp.traceway.dto.authserver;

/** Who asks for access, and to what, for the consent page. */
public record OAuthClientResponse(String clientName, GranteeResponse grantee) {}
