package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.PersonalAccessToken;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** @param prefix how the token starts, for its owner to recognize it */
public record PersonalAccessTokenResponse(String id, String prefix, String name, String scope, @Nullable Instant lastUsedAt,
        @Nullable Instant expiresAt, Instant createdAt) {

    public static PersonalAccessTokenResponse of(PersonalAccessToken token) {
        return new PersonalAccessTokenResponse(token.id(), token.prefix(), token.name(), token.scope(), token.lastUsedAt(),
                token.expiresAt(), token.createdAt());
    }
}
