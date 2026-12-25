package com.tracewayapp.traceway.models.synthetics;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** A public timeline entry of an incident. */
public record IncidentUpdate(int id, int incidentId, String status, String message, @Nullable Integer createdBy,
        Instant createdAt) {
    public static final String INVESTIGATING = "investigating";
    public static final String IDENTIFIED = "identified";
    public static final String MONITORING = "monitoring";
    public static final String RESOLVED = "resolved";
    public static final String NOTE = "update";

    /** An entry the server writes itself when a monitor opens or resolves an incident. */
    public static IncidentUpdate automatic(int incidentId, String status, Instant at) {
        return new IncidentUpdate(0, incidentId, status, "", null, at);
    }

    public IncidentUpdate withId(int newId) {
        return new IncidentUpdate(newId, incidentId, status, message, createdBy, createdAt);
    }
}
