package com.tracewayapp.traceway.dto.setup;

import org.jspecify.annotations.Nullable;

/** The proposal to review; null when no agent made one. */
public record SetupDraftResponse(@Nullable SetupDraft draft) {}
