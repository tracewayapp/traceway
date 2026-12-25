package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.PersonalAccessToken;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** A new personal access token. This is the only time anybody sees the token itself. */
public record CreatedTokenResponse(String id, String name, String prefix, String token, String scope, Instant createdAt,
        @Nullable Instant expiresAt) {

    public static CreatedTokenResponse of(String token, PersonalAccessToken described) {
        return new CreatedTokenResponse(described.id(), described.name(), described.prefix(), token, described.scope(),
                described.createdAt(), described.expiresAt());
    }
}
