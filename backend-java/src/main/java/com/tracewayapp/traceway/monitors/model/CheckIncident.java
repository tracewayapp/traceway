package com.tracewayapp.traceway.monitors.model;

import java.time.Instant;
import java.util.UUID;

/** An outage: opened by a monitor ({@code checkId}) or recorded by hand on a status page ({@code statusPageId}). */
public record CheckIncident(int id, Integer checkId, UUID projectId, Integer statusPageId, String title, Instant startedAt,
                            Instant resolvedAt, String errorMessage) {
    public boolean manual() {
        return statusPageId != null;
    }
}
