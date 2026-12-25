package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record InvitationWithInviter(int id, int organizationId, String email, String role, int invitedBy, String inviterName,
        String status, Instant expiresAt, @Nullable Instant acceptedAt, Instant createdAt) {}
