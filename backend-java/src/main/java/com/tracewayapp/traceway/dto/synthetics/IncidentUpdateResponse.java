package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** An entry of an incident's timeline, without an author when a monitor wrote it. */
public record IncidentUpdateResponse(int id, int incidentId, String status, String message, @Nullable Integer createdBy,
        Instant createdAt) {

    public static IncidentUpdateResponse of(IncidentUpdate update) {
        return new IncidentUpdateResponse(update.id(), update.incidentId(), update.status(), update.message(),
                update.createdBy(), update.createdAt());
    }
}
