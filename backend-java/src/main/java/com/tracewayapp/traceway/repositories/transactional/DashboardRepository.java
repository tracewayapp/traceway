package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardAssignment;
import com.tracewayapp.traceway.models.dashboards.ProjectDashboard;
import com.tracewayapp.traceway.models.dashboards.StarredWidget;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The dashboards of organizations, the projects that show them and the widgets starred there. */
@Repository
public class DashboardRepository {
    private static final String DASHBOARD = "SELECT d.id, d.organization_id, d.name, d.description, d.definition,"
            + " d.template_key, d.created_by, d.created_at, d.updated_at FROM dashboards d ";
    private static final String ASSIGNMENT =
            "SELECT id, project_id, dashboard_id, position, created_at FROM project_dashboards ";
    private static final String STARRED = "SELECT s.id, s.project_id, s.dashboard_id, s.widget_id, s.position, s.col_span,"
            + " s.size, s.created_at FROM starred_dashboard_widgets s ";

    /** The first key of the advisory locks on names, the second one is the organization. */
    private static final int NAMES_LOCK = 824738;

    private final JdbcClient jdbc;
    private final Db db;

    DashboardRepository(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    /** Whether there is any dashboard at all. */
    public boolean exists() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM dashboards)").query(Boolean.class).single();
    }

    /**
     * Until the transaction ends nobody else picks a name in the organization under this lock. Without it two projects created
     * at the same moment would find the same name free, and the second creation would fail.
     */
    public void lockNames(int organizationId) {
        if (!db.isSqlite()) {
            jdbc.sql("SELECT pg_advisory_xact_lock(:lock, :organization)").param("lock", NAMES_LOCK)
                    .param("organization", organizationId).query().listOfRows();
        }
    }

    public Optional<Dashboard> findById(int id) {
        return jdbc.sql(DASHBOARD + "WHERE d.id = :id").param("id", id).query(Dashboard.class).optional();
    }

    /** The dashboard, when the project shows it. */
    public Optional<Dashboard> findApplied(UUID projectId, int dashboardId) {
        return jdbc.sql(DASHBOARD + "WHERE d.id = :id AND EXISTS"
                        + " (SELECT 1 FROM project_dashboards WHERE dashboard_id = d.id AND project_id = :project)")
                .param("id", dashboardId).param("project", projectId).query(Dashboard.class).optional();
    }

    public List<Dashboard> findByOrganization(int organizationId) {
        return jdbc.sql(DASHBOARD + "WHERE d.organization_id = :org ORDER BY d.name ASC, d.id ASC")
                .param("org", organizationId).query(Dashboard.class).list();
    }

    public List<Dashboard> findByTemplate(String templateKey) {
        return jdbc.sql(DASHBOARD + "WHERE d.template_key = :key").param("key", templateKey)
                .query(Dashboard.class).list();
    }

    /** In tab order. */
    public List<Dashboard> findByProject(UUID projectId) {
        return jdbc.sql(DASHBOARD + "JOIN project_dashboards pd ON pd.dashboard_id = d.id"
                        + " WHERE pd.project_id = :project ORDER BY pd.position ASC, pd.id ASC")
                .param("project", projectId).query(Dashboard.class).list();
    }

    public int create(Dashboard dashboard) {
        return Rows.insert(jdbc, "dashboards", dashboard);
    }

    public void update(Dashboard dashboard) {
        Rows.update(jdbc, "dashboards", dashboard);
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM dashboards WHERE id = :id").param("id", id).update();
    }

    public List<ProjectDashboard> findAssignmentsByProject(UUID projectId) {
        return jdbc.sql(ASSIGNMENT + "WHERE project_id = :project ORDER BY position ASC, id ASC")
                .param("project", projectId).query(ProjectDashboard.class).list();
    }

    public List<ProjectDashboard> findAssignmentsByDashboard(int dashboardId) {
        return jdbc.sql(ASSIGNMENT + "WHERE dashboard_id = :dashboard ORDER BY id ASC")
                .param("dashboard", dashboardId).query(ProjectDashboard.class).list();
    }

    public List<DashboardAssignment> findAssignmentsByOrganization(int organizationId) {
        return jdbc.sql("SELECT pd.dashboard_id, pd.project_id FROM project_dashboards pd"
                        + " JOIN dashboards d ON d.id = pd.dashboard_id WHERE d.organization_id = :org"
                        + " ORDER BY pd.project_id ASC, pd.position ASC, pd.dashboard_id ASC")
                .param("org", organizationId).query(DashboardAssignment.class).list();
    }

    public void assign(UUID projectId, int dashboardId, int position) {
        assign(projectId, dashboardId, position, Instant.now());
    }

    /** Does nothing when the project shows the dashboard already. */
    public void assign(UUID projectId, int dashboardId, int position, Instant createdAt) {
        jdbc.sql("INSERT INTO project_dashboards (project_id, dashboard_id, position, created_at)"
                        + " VALUES (:project, :dashboard, :position, :now) ON CONFLICT (project_id, dashboard_id) DO NOTHING")
                .param("project", projectId).param("dashboard", dashboardId).param("position", position)
                .param("now", createdAt).update();
    }

    public void moveAssignment(int assignmentId, int position) {
        jdbc.sql("UPDATE project_dashboards SET position = :position WHERE id = :id")
                .param("position", position).param("id", assignmentId).update();
    }

    public void unassign(UUID projectId, int dashboardId) {
        jdbc.sql("DELETE FROM project_dashboards WHERE project_id = :project AND dashboard_id = :dashboard")
                .param("project", projectId).param("dashboard", dashboardId).update();
    }

    public void unassignEverywhere(int dashboardId) {
        jdbc.sql("DELETE FROM project_dashboards WHERE dashboard_id = :dashboard").param("dashboard", dashboardId)
                .update();
    }

    /** The dashboards that hold a widget starred in the project. */
    public List<Dashboard> findStarredDashboards(UUID projectId) {
        return jdbc.sql(DASHBOARD
                        + "WHERE d.id IN (SELECT dashboard_id FROM starred_dashboard_widgets WHERE project_id = :project)")
                .param("project", projectId).query(Dashboard.class).list();
    }

    /** Stars of dashboards the project still shows, in home page order. */
    public List<StarredWidget> findStarred(UUID projectId) {
        return jdbc.sql(STARRED
                        + "JOIN project_dashboards pd ON pd.dashboard_id = s.dashboard_id AND pd.project_id = s.project_id"
                        + " WHERE s.project_id = :project ORDER BY s.position ASC, s.id ASC")
                .param("project", projectId).query(StarredWidget.class).list();
    }

    public List<StarredWidget> findStarred(UUID projectId, int dashboardId) {
        return jdbc.sql(STARRED
                        + "WHERE s.project_id = :project AND s.dashboard_id = :dashboard ORDER BY s.position ASC, s.id ASC")
                .param("project", projectId).param("dashboard", dashboardId).query(StarredWidget.class).list();
    }

    public Optional<StarredWidget> findStarred(UUID projectId, int dashboardId, String widgetId) {
        return jdbc.sql(STARRED
                        + "WHERE s.project_id = :project AND s.dashboard_id = :dashboard AND s.widget_id = :widget")
                .param("project", projectId).param("dashboard", dashboardId).param("widget", widgetId)
                .query(StarredWidget.class).optional();
    }

    public Optional<StarredWidget> findStarredById(UUID projectId, int id) {
        return jdbc.sql(STARRED + "WHERE s.id = :id AND s.project_id = :project").param("id", id)
                .param("project", projectId).query(StarredWidget.class).optional();
    }

    public void star(StarredWidget s) {
        jdbc.sql("INSERT INTO starred_dashboard_widgets"
                        + " (project_id, dashboard_id, widget_id, position, col_span, size, created_at)"
                        + " VALUES (:project, :dashboard, :widget, :position, :col_span, :size, :created_at)"
                        + " ON CONFLICT (project_id, dashboard_id, widget_id) DO NOTHING")
                .param("project", s.projectId()).param("dashboard", s.dashboardId()).param("widget", s.widgetId())
                .param("position", s.position()).param("col_span", s.colSpan()).param("size", s.size())
                .param("created_at", s.createdAt()).update();
    }

    public void updateStarred(StarredWidget starred) {
        Rows.update(jdbc, "starred_dashboard_widgets", starred);
    }

    public void unstar(UUID projectId, int dashboardId, String widgetId) {
        jdbc.sql("DELETE FROM starred_dashboard_widgets"
                        + " WHERE project_id = :project AND dashboard_id = :dashboard AND widget_id = :widget")
                .param("project", projectId).param("dashboard", dashboardId).param("widget", widgetId).update();
    }

    public void unstarDashboard(UUID projectId, int dashboardId) {
        jdbc.sql("DELETE FROM starred_dashboard_widgets WHERE project_id = :project AND dashboard_id = :dashboard")
                .param("project", projectId).param("dashboard", dashboardId).update();
    }

    public void unstarDashboardEverywhere(int dashboardId) {
        jdbc.sql("DELETE FROM starred_dashboard_widgets WHERE dashboard_id = :dashboard")
                .param("dashboard", dashboardId).update();
    }

    public void unstarWidgetEverywhere(int dashboardId, String widgetId) {
        jdbc.sql("DELETE FROM starred_dashboard_widgets WHERE dashboard_id = :dashboard AND widget_id = :widget")
                .param("dashboard", dashboardId).param("widget", widgetId).update();
    }
}
