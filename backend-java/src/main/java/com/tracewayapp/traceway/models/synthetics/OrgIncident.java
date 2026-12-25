package com.tracewayapp.traceway.models.synthetics;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** An incident with the names of what it belongs to. */
public record OrgIncident(int id, @Nullable Integer checkId, @Nullable UUID projectId, @Nullable Integer statusPageId,
        String title, Instant startedAt, @Nullable Instant resolvedAt, String errorMessage, @Nullable String checkName,
        @Nullable String statusPageName) {
    public CheckIncident incident() {
        return new CheckIncident(id, checkId, projectId, statusPageId, title, startedAt, resolvedAt, errorMessage);
    }
}
