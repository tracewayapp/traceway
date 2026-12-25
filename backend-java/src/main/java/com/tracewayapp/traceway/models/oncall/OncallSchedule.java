package com.tracewayapp.traceway.models.oncall;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Who of a team takes over from whom, and when. {@code definition} is a {@link ScheduleDefinition}. */
public record OncallSchedule(int id, int organizationId, int teamId, String name, String description, String timezone,
        RawJson definition, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {

    public static OncallSchedule created(int organizationId, int teamId, String name, String description, String timezone,
            RawJson definition, int createdBy) {
        Instant now = Instant.now();
        return new OncallSchedule(0, organizationId, teamId, name, description, timezone, definition, createdBy, now, now);
    }

    public OncallSchedule withId(int id) {
        return new OncallSchedule(id, organizationId, teamId, name, description, timezone, definition, createdBy, createdAt,
                updatedAt);
    }

    public OncallSchedule edited(int teamId, String name, String description, String timezone, RawJson definition) {
        return new OncallSchedule(id, organizationId, teamId, name, description, timezone, definition, createdBy, createdAt,
                Instant.now());
    }

    public OncallSchedule withDefinition(RawJson definition) {
        return edited(teamId, name, description, timezone, definition);
    }
}
