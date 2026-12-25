package com.tracewayapp.traceway.models.authserver;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** One token of the family a login opened. */
public record RefreshToken(
        String familyId, int userId, String clientId, String scope, boolean revoked, @Nullable Instant usedAt,
        Instant expiresAt) {}
