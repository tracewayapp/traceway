package com.tracewayapp.traceway.models.oncall;

import java.time.Instant;

/** A group of people who own projects and take turns being on call. */
public record Team(int id, int organizationId, String name, String description, Instant createdAt, Instant updatedAt) {
    public static Team created(int organizationId, String name, String description) {
        Instant now = Instant.now();
        return new Team(0, organizationId, name, description, now, now);
    }

    public Team withId(int id) {
        return new Team(id, organizationId, name, description, createdAt, updatedAt);
    }

    public Team edited(String name, String description) {
        return new Team(id, organizationId, name, description, createdAt, Instant.now());
    }
}
