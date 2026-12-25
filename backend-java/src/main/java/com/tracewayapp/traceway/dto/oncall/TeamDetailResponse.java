package com.tracewayapp.traceway.dto.oncall;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.oncall.TeamMemberWithUser;
import com.tracewayapp.traceway.models.oncall.TeamProjectRow;
import com.tracewayapp.traceway.models.oncall.TeamWithCounts;
import java.util.List;
import java.util.UUID;

/** A team with its members, in their order, and the projects it owns. */
public record TeamDetailResponse(@JsonUnwrapped TeamSummaryResponse team, List<Member> members, List<Project> projects) {
    public record Member(int teamId, int userId, int position, String name, String email) {}

    public record Project(UUID projectId, String name) {}

    public static TeamDetailResponse of(TeamWithCounts team, List<TeamMemberWithUser> members, List<TeamProjectRow> projects) {
        return new TeamDetailResponse(TeamSummaryResponse.of(team),
                members.stream().map(member -> new Member(member.teamId(), member.userId(), member.position(), member.name(),
                        member.email())).toList(),
                projects.stream().map(project -> new Project(project.projectId(), project.name())).toList());
    }
}
