package com.tracewayapp.traceway.models.metrics;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A {@link SavedFilter} with the name of whoever saved it, null when that account is gone. */
public record SavedFilterWithCreator(int id, UUID projectId, @Nullable Integer ownerId, String page, String name,
        String query, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt, @Nullable String createdByName) {}
