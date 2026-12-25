package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.oncall.ProjectTeam;
import com.tracewayapp.traceway.models.oncall.Team;
import com.tracewayapp.traceway.models.oncall.TeamMember;
import com.tracewayapp.traceway.models.oncall.TeamMemberWithUser;
import com.tracewayapp.traceway.models.oncall.TeamProjectRow;
import com.tracewayapp.traceway.models.oncall.TeamWithCounts;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Teams with their ordered members and the projects they own. */
@Repository
public class TeamRepository {
    private static final String SELECT = "SELECT t.id, t.organization_id, t.name, t.description, t.created_at, t.updated_at"
            + " FROM teams t ";

    private final JdbcClient jdbc;

    TeamRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Team> findById(int id) {
        return jdbc.sql(SELECT + "WHERE t.id = :id").param("id", id).query(Team.class).optional();
    }

    public Optional<Team> findByName(int organizationId, String name) {
        return jdbc.sql(SELECT + "WHERE t.organization_id = :org AND LOWER(t.name) = LOWER(:name)")
                .param("org", organizationId).param("name", name).query(Team.class).optional();
    }

    public List<TeamWithCounts> listByOrganization(int organizationId) {
        return jdbc.sql("SELECT t.id, t.organization_id, t.name, t.description, t.created_at, t.updated_at,"
                        + " (SELECT COUNT(*) FROM team_members tm WHERE tm.team_id = t.id) as member_count,"
                        + " (SELECT COUNT(*) FROM project_teams pt WHERE pt.team_id = t.id) as project_count,"
                        + " (SELECT COUNT(*) FROM oncall_schedules s WHERE s.team_id = t.id) as schedule_count"
                        + " FROM teams t WHERE t.organization_id = :org ORDER BY t.name ASC, t.id ASC")
                .param("org", organizationId).query(TeamWithCounts.class).list();
    }

    public int create(Team team) {
        return Rows.insert(jdbc, "teams", team);
    }

    public void update(Team team) {
        Rows.update(jdbc, "teams", team);
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM teams WHERE id = :id").param("id", id).update();
    }

    /** Replaces the members; the order of the list is their position. */
    public void setMembers(int teamId, List<Integer> orderedUserIds) {
        jdbc.sql("DELETE FROM team_members WHERE team_id = :id").param("id", teamId).update();
        Instant now = Instant.now();
        for (int i = 0; i < orderedUserIds.size(); i++) {
            Rows.insert(jdbc, "team_members", new TeamMember(0, teamId, orderedUserIds.get(i), i, now));
        }
    }

    public List<TeamMemberWithUser> listMembers(int organizationId) {
        return jdbc.sql("SELECT tm.team_id, tm.user_id, tm.position, u.name, u.email FROM team_members tm"
                        + " JOIN teams t ON t.id = tm.team_id JOIN users u ON u.id = tm.user_id WHERE t.organization_id = :org"
                        + " ORDER BY tm.team_id ASC, tm.position ASC, tm.id ASC")
                .param("org", organizationId).query(TeamMemberWithUser.class).list();
    }

    public List<Integer> memberUserIds(int teamId) {
        return jdbc.sql("SELECT user_id FROM team_members WHERE team_id = :id ORDER BY position ASC, id ASC")
                .param("id", teamId).query(Integer.class).list();
    }

    public void removeUserFromOrgTeams(int organizationId, int userId) {
        jdbc.sql("DELETE FROM team_members WHERE user_id = :user_id"
                        + " AND team_id IN (SELECT id FROM teams WHERE organization_id = :org)")
                .param("user_id", userId).param("org", organizationId).update();
    }

    public void setProjects(int teamId, List<UUID> projectIds) {
        jdbc.sql("DELETE FROM project_teams WHERE team_id = :id").param("id", teamId).update();
        Instant now = Instant.now();
        for (UUID projectId : projectIds) {
            Rows.insert(jdbc, "project_teams", new ProjectTeam(0, projectId, teamId, now));
        }
    }

    public List<TeamProjectRow> listProjects(int organizationId) {
        return jdbc.sql("SELECT pt.team_id, pt.project_id, p.name FROM project_teams pt JOIN teams t ON t.id = pt.team_id"
                        + " JOIN projects p ON p.id = pt.project_id WHERE t.organization_id = :org"
                        + " ORDER BY pt.team_id ASC, p.name ASC")
                .param("org", organizationId).query(TeamProjectRow.class).list();
    }

    public Optional<ProjectTeam> findProjectTeam(UUID projectId) {
        return jdbc.sql("SELECT id, project_id, team_id, created_at FROM project_teams WHERE project_id = :project_id")
                .param("project_id", projectId).query(ProjectTeam.class).optional();
    }

    public Optional<Team> findTeamForProject(UUID projectId) {
        return jdbc.sql(SELECT + "JOIN project_teams pt ON pt.team_id = t.id WHERE pt.project_id = :project_id")
                .param("project_id", projectId).query(Team.class).optional();
    }
}
