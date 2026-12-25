package com.tracewayapp.traceway.models.accounts;

/** The tokens of a login that is not a dashboard session. */
public record TokenSet(String accessToken, String refreshToken, String tokenType, int expiresIn, String email, String scope) {}
