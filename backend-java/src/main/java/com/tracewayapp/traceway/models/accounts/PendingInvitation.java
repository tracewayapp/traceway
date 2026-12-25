package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;

public record PendingInvitation(int id, int organizationId, String organizationName, String inviterName, String role,
        Instant expiresAt, Instant createdAt) {}
