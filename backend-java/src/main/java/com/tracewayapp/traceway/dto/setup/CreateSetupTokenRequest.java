package com.tracewayapp.traceway.dto.setup;

import jakarta.validation.constraints.Min;

public record CreateSetupTokenRequest(@Min(1) int organizationId) {}
