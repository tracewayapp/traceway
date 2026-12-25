package com.tracewayapp.traceway.models.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;

public record Dashboard(int id, int organizationId, String name, String description, RawJson definition,
                        String templateKey, Integer createdBy, Instant createdAt, Instant updatedAt) {
    /** A new row: the database picks the id. */
    public static Dashboard draft(int organizationId, String name, String description, RawJson definition, String templateKey,
                           Integer createdBy) {
        Instant now = Instant.now();
        return new Dashboard(0, organizationId, name, description, definition, templateKey, createdBy, now, now);
    }

    public Dashboard withId(int id) {
        return new Dashboard(id, organizationId, name, description, definition, templateKey, createdBy, createdAt, updatedAt);
    }

    /** The same dashboard changed just now. */
    public Dashboard edited(String name, String description, RawJson definition) {
        return new Dashboard(id, organizationId, name, description, definition, templateKey, createdBy, createdAt,
                Instant.now());
    }
}
