package com.tracewayapp.traceway.models.authserver;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** A login on another device; {@code userId} is null until it is approved. */
public record DeviceAuthorization(
        String userCode, String clientId, String status, @Nullable Integer userId, int intervalSeconds,
        @Nullable Instant lastPolledAt, Instant expiresAt, Instant createdAt) {}
