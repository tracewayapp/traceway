package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardAssignment;
import com.tracewayapp.traceway.dashboards.DashboardModels.ProjectDashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.StarredWidget;
import com.tracewayapp.traceway.db.Rows;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlDashboardRepository implements DashboardRepository {
    private static final String DASHBOARD = "SELECT d.id, d.organization_id, d.name, d.description, d.definition,"
            + " d.template_key, d.created_by, d.created_at, d.updated_at FROM dashboards d ";
    private static final String ASSIGNMENT =
            "SELECT id, project_id, dashboard_id, position, created_at FROM project_dashboards ";
    private static final String STARRED = "SELECT s.id, s.project_id, s.dashboard_id, s.widget_id, s.position, s.col_span,"
            + " s.size, s.created_at FROM starred_dashboard_widgets s ";

    @Inject
    SqlDashboardRepository() {
}

    @Override
    public Optional<Dashboard> findById(Handle tx, int id) {
        return tx.createQuery(DASHBOARD + "WHERE d.id = :id").bind("id", id).mapTo(Dashboard.class).findFirst();
    }

    @Override
    public Optional<Dashboard> findApplied(Handle tx, UUID projectId, int dashboardId) {
        return tx.createQuery(DASHBOARD + "WHERE d.id = :id AND EXISTS"
                        + " (SELECT 1 FROM project_dashboards WHERE dashboard_id = d.id AND project_id = :project)")
                .bind("id", dashboardId).bind("project", projectId).mapTo(Dashboard.class).findFirst();
    }

    @Override
    public List<Dashboard> findByOrganization(Handle tx, int organizationId) {
        return tx.createQuery(DASHBOARD + "WHERE d.organization_id = :org ORDER BY d.name ASC, d.id ASC")
                .bind("org", organizationId).mapTo(Dashboard.class).list();
    }

    @Override
    public List<Dashboard> findByTemplate(Handle tx, String templateKey) {
        return tx.createQuery(DASHBOARD + "WHERE d.template_key = :key").bind("key", templateKey)
                .mapTo(Dashboard.class).list();
    }

    @Override
    public List<Dashboard> findByProject(Handle tx, UUID projectId) {
        return tx.createQuery(DASHBOARD + "JOIN project_dashboards pd ON pd.dashboard_id = d.id"
                        + " WHERE pd.project_id = :project ORDER BY pd.position ASC, pd.id ASC")
                .bind("project", projectId).mapTo(Dashboard.class).list();
    }

    @Override
    public int create(Handle tx, Dashboard dashboard) {
        return Rows.insert(tx, "dashboards", dashboard);
    }

    @Override
    public void update(Handle tx, Dashboard dashboard) {
        Rows.update(tx, "dashboards", dashboard);
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM dashboards WHERE id = :id").bind("id", id).execute();
    }

    @Override
    public List<ProjectDashboard> findAssignmentsByProject(Handle tx, UUID projectId) {
        return tx.createQuery(ASSIGNMENT + "WHERE project_id = :project ORDER BY position ASC, id ASC")
                .bind("project", projectId).mapTo(ProjectDashboard.class).list();
    }

    @Override
    public List<ProjectDashboard> findAssignmentsByDashboard(Handle tx, int dashboardId) {
        return tx.createQuery(ASSIGNMENT + "WHERE dashboard_id = :dashboard ORDER BY id ASC")
                .bind("dashboard", dashboardId).mapTo(ProjectDashboard.class).list();
    }

    @Override
    public List<DashboardAssignment> findAssignmentsByOrganization(Handle tx, int organizationId) {
        return tx.createQuery("SELECT pd.dashboard_id, pd.project_id FROM project_dashboards pd"
                        + " JOIN dashboards d ON d.id = pd.dashboard_id WHERE d.organization_id = :org"
                        + " ORDER BY pd.project_id ASC, pd.position ASC, pd.dashboard_id ASC")
                .bind("org", organizationId).mapTo(DashboardAssignment.class).list();
    }

    @Override
    public void assign(Handle tx, UUID projectId, int dashboardId, int position, Instant createdAt) {
        tx.createUpdate("INSERT INTO project_dashboards (project_id, dashboard_id, position, created_at)"
                        + " VALUES (:project, :dashboard, :position, :now) ON CONFLICT (project_id, dashboard_id) DO NOTHING")
                .bind("project", projectId).bind("dashboard", dashboardId).bind("position", position)
                .bind("now", createdAt).execute();
    }

    @Override
    public void moveAssignment(Handle tx, int assignmentId, int position) {
        tx.createUpdate("UPDATE project_dashboards SET position = :position WHERE id = :id")
                .bind("position", position).bind("id", assignmentId).execute();
    }

    @Override
    public void unassign(Handle tx, UUID projectId, int dashboardId) {
        tx.createUpdate("DELETE FROM project_dashboards WHERE project_id = :project AND dashboard_id = :dashboard")
                .bind("project", projectId).bind("dashboard", dashboardId).execute();
    }

    @Override
    public void unassignEverywhere(Handle tx, int dashboardId) {
        tx.createUpdate("DELETE FROM project_dashboards WHERE dashboard_id = :dashboard").bind("dashboard", dashboardId)
                .execute();
    }

    @Override
    public List<Dashboard> findStarredDashboards(Handle tx, UUID projectId) {
        return tx.createQuery(DASHBOARD
                        + "WHERE d.id IN (SELECT dashboard_id FROM starred_dashboard_widgets WHERE project_id = :project)")
                .bind("project", projectId).mapTo(Dashboard.class).list();
    }

    @Override
    public List<StarredWidget> findStarred(Handle tx, UUID projectId) {
        return tx.createQuery(STARRED
                        + "JOIN project_dashboards pd ON pd.dashboard_id = s.dashboard_id AND pd.project_id = s.project_id"
                        + " WHERE s.project_id = :project ORDER BY s.position ASC, s.id ASC")
                .bind("project", projectId).mapTo(StarredWidget.class).list();
    }

    @Override
    public List<StarredWidget> findStarred(Handle tx, UUID projectId, int dashboardId) {
        return tx.createQuery(STARRED
                        + "WHERE s.project_id = :project AND s.dashboard_id = :dashboard ORDER BY s.position ASC, s.id ASC")
                .bind("project", projectId).bind("dashboard", dashboardId).mapTo(StarredWidget.class).list();
    }

    @Override
    public Optional<StarredWidget> findStarred(Handle tx, UUID projectId, int dashboardId, String widgetId) {
        return tx.createQuery(STARRED
                        + "WHERE s.project_id = :project AND s.dashboard_id = :dashboard AND s.widget_id = :widget")
                .bind("project", projectId).bind("dashboard", dashboardId).bind("widget", widgetId)
                .mapTo(StarredWidget.class).findFirst();
    }

    @Override
    public Optional<StarredWidget> findStarredById(Handle tx, UUID projectId, int id) {
        return tx.createQuery(STARRED + "WHERE s.id = :id AND s.project_id = :project").bind("id", id)
                .bind("project", projectId).mapTo(StarredWidget.class).findFirst();
    }

    @Override
    public void star(Handle tx, StarredWidget s) {
        tx.createUpdate("INSERT INTO starred_dashboard_widgets"
                        + " (project_id, dashboard_id, widget_id, position, col_span, size, created_at)"
                        + " VALUES (:project, :dashboard, :widget, :position, :col_span, :size, :created_at)"
                        + " ON CONFLICT (project_id, dashboard_id, widget_id) DO NOTHING")
                .bind("project", s.projectId()).bind("dashboard", s.dashboardId()).bind("widget", s.widgetId())
                .bind("position", s.position()).bind("col_span", s.colSpan()).bind("size", s.size())
                .bind("created_at", s.createdAt()).execute();
    }

    @Override
    public void updateStarred(Handle tx, StarredWidget starred) {
        Rows.update(tx, "starred_dashboard_widgets", starred);
    }

    @Override
    public void unstar(Handle tx, UUID projectId, int dashboardId, String widgetId) {
        tx.createUpdate("DELETE FROM starred_dashboard_widgets"
                        + " WHERE project_id = :project AND dashboard_id = :dashboard AND widget_id = :widget")
                .bind("project", projectId).bind("dashboard", dashboardId).bind("widget", widgetId).execute();
    }

    @Override
    public void unstarDashboard(Handle tx, UUID projectId, int dashboardId) {
        tx.createUpdate("DELETE FROM starred_dashboard_widgets WHERE project_id = :project AND dashboard_id = :dashboard")
                .bind("project", projectId).bind("dashboard", dashboardId).execute();
    }

    @Override
    public void unstarDashboardEverywhere(Handle tx, int dashboardId) {
        tx.createUpdate("DELETE FROM starred_dashboard_widgets WHERE dashboard_id = :dashboard")
                .bind("dashboard", dashboardId).execute();
    }

    @Override
    public void unstarWidgetEverywhere(Handle tx, int dashboardId, String widgetId) {
        tx.createUpdate("DELETE FROM starred_dashboard_widgets WHERE dashboard_id = :dashboard AND widget_id = :widget")
                .bind("dashboard", dashboardId).bind("widget", widgetId).execute();
    }
}
