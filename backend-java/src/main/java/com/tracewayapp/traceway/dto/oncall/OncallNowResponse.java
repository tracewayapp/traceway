package com.tracewayapp.traceway.dto.oncall;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Who is on call in an organization right now, by team and schedule. */
public record OncallNowResponse(List<TeamOnCall> teams) {
    public record TeamOnCall(TeamSummaryResponse team, List<ScheduleOnCall> schedules) {}

    /**
     * @param oncall nobody, or the one person on call until {@code until}
     * @param nextUp who takes over at {@code nextAt}, null when nobody does in the next weeks
     */
    public record ScheduleOnCall(int id, String name, List<OncallUserResponse> oncall, @Nullable Instant until,
            @Nullable OncallUserResponse nextUp, @Nullable Instant nextAt) {}
}
