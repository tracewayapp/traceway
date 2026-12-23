package com.tracewayapp.traceway.monitors.model;

import java.time.Instant;
import java.util.Set;

/** A public timeline entry of an incident. */
public record IncidentUpdate(int id, int incidentId, String status, String message, Integer createdBy, Instant createdAt) {
    public static final String INVESTIGATING = "investigating";
    public static final String RESOLVED = "resolved";
    public static final String NOTE = "update";
    public static final Set<String> STATUSES = Set.of(INVESTIGATING, "identified", "monitoring", RESOLVED, NOTE);

    /** An entry the server writes itself when a monitor opens or resolves an incident. */
    public static IncidentUpdate automatic(int incidentId, String status, Instant at) {
        return new IncidentUpdate(0, incidentId, status, "", null, at);
    }
}
