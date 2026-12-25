package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** What authentication needs of a token. */
public record ActivePat(String id, int userId, String email, String scope, @Nullable Instant lastUsedAt) {}
