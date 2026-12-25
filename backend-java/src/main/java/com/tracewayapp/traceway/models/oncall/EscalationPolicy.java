package com.tracewayapp.traceway.models.oncall;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Whom a page goes to until somebody takes it. {@code definition} is a {@link PolicyDefinition}. */
public record EscalationPolicy(int id, int organizationId, String name, RawJson definition, @Nullable Integer createdBy,
        Instant createdAt, Instant updatedAt) {

    public static EscalationPolicy created(int organizationId, String name, RawJson definition, int createdBy) {
        Instant now = Instant.now();
        return new EscalationPolicy(0, organizationId, name, definition, createdBy, now, now);
    }

    public EscalationPolicy withId(int id) {
        return new EscalationPolicy(id, organizationId, name, definition, createdBy, createdAt, updatedAt);
    }

    public EscalationPolicy edited(String name, RawJson definition) {
        return new EscalationPolicy(id, organizationId, name, definition, createdBy, createdAt, Instant.now());
    }
}
