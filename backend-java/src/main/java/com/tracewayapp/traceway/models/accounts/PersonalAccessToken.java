package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * What is known of a token besides its hash.
 *
 * @param prefix its first characters, which its owner tells it by
 */
public record PersonalAccessToken(String id, String prefix, String name, String scope, @Nullable Instant lastUsedAt,
        @Nullable Instant expiresAt, Instant createdAt) {}
