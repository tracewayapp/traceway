package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.oncall.OncallModels.ProjectTeam;
import com.tracewayapp.traceway.oncall.OncallModels.Team;
import com.tracewayapp.traceway.oncall.OncallModels.TeamMemberWithUser;
import com.tracewayapp.traceway.oncall.OncallModels.TeamProjectRow;
import com.tracewayapp.traceway.oncall.OncallModels.TeamWithCounts;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

public interface TeamRepository {
    static TeamRepository get() {
        return Repositories.get(TeamRepository.class);
    }

    Optional<Team> findById(Handle tx, int id);

    Optional<Team> findByName(Handle tx, int organizationId, String name);

    List<TeamWithCounts> listByOrganization(Handle tx, int organizationId);

    int create(Handle tx, Team team);

    void update(Handle tx, Team team);

    void delete(Handle tx, int id);

    /** Replaces the members; the order of the list is their position. */
    void setMembers(Handle tx, int teamId, List<Integer> orderedUserIds);

    List<TeamMemberWithUser> listMembers(Handle tx, int organizationId);

    List<Integer> memberUserIds(Handle tx, int teamId);

    void removeUserFromOrgTeams(Handle tx, int organizationId, int userId);

    void setProjects(Handle tx, int teamId, List<UUID> projectIds);

    List<TeamProjectRow> listProjects(Handle tx, int organizationId);

    Optional<ProjectTeam> findProjectTeam(Handle tx, UUID projectId);

    Optional<Team> findTeamForProject(Handle tx, UUID projectId);
}
