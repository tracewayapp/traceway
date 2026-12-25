package com.tracewayapp.traceway.dto.oncall;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A schedule rendered over a time range.
 *
 * @param shifts who is on call in the end, all layers and overrides applied
 * @param users  the people in the shifts by id, null for one who left the organization
 */
public record ScheduleTimelineResponse(@JsonProperty("final") List<ShiftResponse> shifts, Instant from, List<LayerShifts> layers,
        Subject schedule, Instant to, Map<String, @Nullable User> users) {
    /** What one layer says on its own. */
    public record LayerShifts(String id, String name, List<ShiftResponse> shifts) {}

    public record Subject(int id, String name, int teamId, String timezone) {
        public static Subject of(OncallSchedule schedule) {
            return new Subject(schedule.id(), schedule.name(), schedule.teamId(), schedule.timezone());
        }
    }

    public record User(String name, String email) {}
}
