package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** An outage of a monitor ({@code checkId}), or one recorded by hand on a status page ({@code statusPageId}). */
public record IncidentResponse(int id, @Nullable Integer checkId, @Nullable UUID projectId, @Nullable Integer statusPageId,
        String title, Instant startedAt, @Nullable Instant resolvedAt, String errorMessage) {

    public static IncidentResponse of(CheckIncident incident) {
        return new IncidentResponse(incident.id(), incident.checkId(), incident.projectId(), incident.statusPageId(),
                incident.title(), incident.startedAt(), incident.resolvedAt(), incident.errorMessage());
    }
}
