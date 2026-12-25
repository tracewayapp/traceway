package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.TeamWithCounts;
import java.time.Instant;

/** A team and how much belongs to it. */
public record TeamSummaryResponse(int id, int organizationId, String name, String description, Instant createdAt,
        Instant updatedAt, int memberCount, int projectCount, int scheduleCount) {

    public static TeamSummaryResponse of(TeamWithCounts team) {
        return new TeamSummaryResponse(team.id(), team.organizationId(), team.name(), team.description(), team.createdAt(),
                team.updatedAt(), team.memberCount(), team.projectCount(), team.scheduleCount());
    }
}
