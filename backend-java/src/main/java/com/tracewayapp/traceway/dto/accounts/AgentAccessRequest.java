package com.tracewayapp.traceway.dto.accounts;

import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;

public record AgentAccessRequest(@NotNull(message = "agentWriteEnabled is required") @Nullable Boolean agentWriteEnabled) {}
