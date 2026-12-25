package com.tracewayapp.traceway.models.setup;

import java.time.Instant;

/** A setup token that still counts, and whose it is. */
public record ActiveSetupToken(int userId, int organizationId, String email, Instant expiresAt) {}
