package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.Team;
import java.time.Instant;

/** A group of people who own projects and take turns being on call. */
public record TeamResponse(int id, int organizationId, String name, String description, Instant createdAt, Instant updatedAt) {
    public static TeamResponse of(Team team) {
        return new TeamResponse(team.id(), team.organizationId(), team.name(), team.description(), team.createdAt(),
                team.updatedAt());
    }
}
