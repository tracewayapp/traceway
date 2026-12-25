package com.tracewayapp.traceway.dto.accounts;

import org.jspecify.annotations.Nullable;

/**
 * @param expiresInDays null for a token that does not expire, which a write token has to
 * @param scope         {@code read}, also when it is empty, or {@code write}
 */
public record CreateTokenRequest(String name, @Nullable Integer expiresInDays, String scope) {}
