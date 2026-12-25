package com.tracewayapp.traceway.dto.setup;

import java.time.Instant;

/** A token for the setup prompt, which is shown only now. */
public record CreatedSetupTokenResponse(String token, String prefix, Instant expiresAt, int organizationId, String backendUrl) {}
