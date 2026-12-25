package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An account.
 *
 * @param password        hashed; empty for one that only signs in through a provider
 * @param emailVerifiedAt when the owner proved the address is theirs, if they did
 */
public record User(int id, String email, String name, String password, Instant createdAt, @Nullable String oauthProvider,
        @Nullable String oauthUserId, @Nullable String avatarUrl, @Nullable Instant emailVerifiedAt) {
    public static final String COLUMNS =
            "id, email, name, password, created_at, oauth_provider, oauth_user_id, avatar_url, email_verified_at";
}
