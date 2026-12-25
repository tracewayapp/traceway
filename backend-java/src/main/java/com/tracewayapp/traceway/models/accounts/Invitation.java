package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** @param token the secret of the link in its email */
public record Invitation(int id, int organizationId, String email, String role, String token, int invitedBy, String status,
        Instant expiresAt, @Nullable Instant acceptedAt, Instant createdAt) {}
