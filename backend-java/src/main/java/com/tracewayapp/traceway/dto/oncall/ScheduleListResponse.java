package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import java.util.List;

/** The schedules of an organization, by name. */
public record ScheduleListResponse(List<ScheduleResponse> schedules) {
    public static ScheduleListResponse of(List<OncallSchedule> schedules) {
        return new ScheduleListResponse(schedules.stream().map(ScheduleResponse::of).toList());
    }
}
