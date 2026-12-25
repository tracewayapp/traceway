package com.tracewayapp.traceway.models.authserver;

import java.time.Instant;

/** What an authorization code was approved for. */
public record AuthorizationCode(
        String clientId, int userId, String redirectUri, String codeChallenge, String scope, Instant expiresAt) {}
