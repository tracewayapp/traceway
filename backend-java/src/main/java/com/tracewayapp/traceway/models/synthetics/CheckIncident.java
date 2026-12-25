package com.tracewayapp.traceway.models.synthetics;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** An outage: opened by a monitor ({@code checkId}) or recorded by hand on a status page ({@code statusPageId}). */
public record CheckIncident(int id, @Nullable Integer checkId, @Nullable UUID projectId, @Nullable Integer statusPageId,
        String title, Instant startedAt, @Nullable Instant resolvedAt, String errorMessage) {
    /** One recorded by hand; the database assigns the id. */
    public static CheckIncident recorded(int statusPageId, String title, Instant startedAt, @Nullable Instant resolvedAt) {
        return new CheckIncident(0, null, null, statusPageId, title, startedAt, resolvedAt, "");
    }

    public boolean manual() {
        return statusPageId != null;
    }

    public CheckIncident withId(int newId) {
        return new CheckIncident(newId, checkId, projectId, statusPageId, title, startedAt, resolvedAt, errorMessage);
    }

    public CheckIncident edited(String newTitle, Instant newStart, @Nullable Instant newEnd) {
        return new CheckIncident(id, checkId, projectId, statusPageId, newTitle, newStart, newEnd, errorMessage);
    }
}
