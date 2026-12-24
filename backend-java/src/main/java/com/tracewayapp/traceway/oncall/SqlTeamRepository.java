package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.oncall.OncallModels.ProjectTeam;
import com.tracewayapp.traceway.oncall.OncallModels.Team;
import com.tracewayapp.traceway.oncall.OncallModels.TeamMember;
import com.tracewayapp.traceway.oncall.OncallModels.TeamMemberWithUser;
import com.tracewayapp.traceway.oncall.OncallModels.TeamProjectRow;
import com.tracewayapp.traceway.oncall.OncallModels.TeamWithCounts;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlTeamRepository implements TeamRepository {
    private static final String SELECT = "SELECT t.id, t.organization_id, t.name, t.description, t.created_at, t.updated_at"
            + " FROM teams t ";

    @Inject
    SqlTeamRepository() {
}

    @Override
    public Optional<Team> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + "WHERE t.id = :id").bind("id", id).mapTo(Team.class).findFirst();
    }

    @Override
    public Optional<Team> findByName(Handle tx, int organizationId, String name) {
        return tx.createQuery(SELECT + "WHERE t.organization_id = :org AND LOWER(t.name) = LOWER(:name)")
                .bind("org", organizationId).bind("name", name).mapTo(Team.class).findFirst();
    }

    @Override
    public List<TeamWithCounts> listByOrganization(Handle tx, int organizationId) {
        return tx.createQuery("SELECT t.id, t.organization_id, t.name, t.description, t.created_at, t.updated_at,"
                        + " (SELECT COUNT(*) FROM team_members tm WHERE tm.team_id = t.id) as member_count,"
                        + " (SELECT COUNT(*) FROM project_teams pt WHERE pt.team_id = t.id) as project_count,"
                        + " (SELECT COUNT(*) FROM oncall_schedules s WHERE s.team_id = t.id) as schedule_count"
                        + " FROM teams t WHERE t.organization_id = :org ORDER BY t.name ASC, t.id ASC")
                .bind("org", organizationId).mapTo(TeamWithCounts.class).list();
    }

    @Override
    public int create(Handle tx, Team team) {
        return Rows.insert(tx, "teams", team);
    }

    @Override
    public void update(Handle tx, Team team) {
        Rows.update(tx, "teams", team);
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM teams WHERE id = :id").bind("id", id).execute();
    }

    /** Replaces the members; the order of the list is their position. */
    @Override
    public void setMembers(Handle tx, int teamId, List<Integer> orderedUserIds) {
        tx.createUpdate("DELETE FROM team_members WHERE team_id = :id").bind("id", teamId).execute();
        Instant now = Instant.now();
        for (int i = 0; i < orderedUserIds.size(); i++) {
            Rows.insert(tx, "team_members", new TeamMember(0, teamId, orderedUserIds.get(i), i, now));
        }
    }

    @Override
    public List<TeamMemberWithUser> listMembers(Handle tx, int organizationId) {
        return tx.createQuery("SELECT tm.team_id, tm.user_id, tm.position, u.name, u.email FROM team_members tm"
                        + " JOIN teams t ON t.id = tm.team_id JOIN users u ON u.id = tm.user_id WHERE t.organization_id = :org"
                        + " ORDER BY tm.team_id ASC, tm.position ASC, tm.id ASC")
                .bind("org", organizationId).mapTo(TeamMemberWithUser.class).list();
    }

    @Override
    public List<Integer> memberUserIds(Handle tx, int teamId) {
        return tx.createQuery("SELECT user_id FROM team_members WHERE team_id = :id ORDER BY position ASC, id ASC")
                .bind("id", teamId).mapTo(Integer.class).list();
    }

    @Override
    public void removeUserFromOrgTeams(Handle tx, int organizationId, int userId) {
        tx.createUpdate("DELETE FROM team_members WHERE user_id = :user_id"
                        + " AND team_id IN (SELECT id FROM teams WHERE organization_id = :org)")
                .bind("user_id", userId).bind("org", organizationId).execute();
    }

    @Override
    public void setProjects(Handle tx, int teamId, List<UUID> projectIds) {
        tx.createUpdate("DELETE FROM project_teams WHERE team_id = :id").bind("id", teamId).execute();
        Instant now = Instant.now();
        for (UUID projectId : projectIds) {
            Rows.insert(tx, "project_teams", new ProjectTeam(0, projectId, teamId, now));
        }
    }

    @Override
    public List<TeamProjectRow> listProjects(Handle tx, int organizationId) {
        return tx.createQuery("SELECT pt.team_id, pt.project_id, p.name FROM project_teams pt JOIN teams t ON t.id = pt.team_id"
                        + " JOIN projects p ON p.id = pt.project_id WHERE t.organization_id = :org"
                        + " ORDER BY pt.team_id ASC, p.name ASC")
                .bind("org", organizationId).mapTo(TeamProjectRow.class).list();
    }

    @Override
    public Optional<ProjectTeam> findProjectTeam(Handle tx, UUID projectId) {
        return tx.createQuery("SELECT id, project_id, team_id, created_at FROM project_teams WHERE project_id = :project_id")
                .bind("project_id", projectId).mapTo(ProjectTeam.class).findFirst();
    }

    @Override
    public Optional<Team> findTeamForProject(Handle tx, UUID projectId) {
        return tx.createQuery(SELECT + "JOIN project_teams pt ON pt.team_id = t.id WHERE pt.project_id = :project_id")
                .bind("project_id", projectId).mapTo(Team.class).findFirst();
    }
}
