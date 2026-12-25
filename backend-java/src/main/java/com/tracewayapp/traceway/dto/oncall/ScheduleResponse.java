package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Who of a team takes over from whom, and when. */
public record ScheduleResponse(int id, int organizationId, int teamId, String name, String description, String timezone,
        RawJson definition, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {

    public static ScheduleResponse of(OncallSchedule schedule) {
        return new ScheduleResponse(schedule.id(), schedule.organizationId(), schedule.teamId(), schedule.name(),
                schedule.description(), schedule.timezone(), schedule.definition(), schedule.createdBy(), schedule.createdAt(),
                schedule.updatedAt());
    }
}
