package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardAssignment;
import com.tracewayapp.traceway.dashboards.DashboardModels.ProjectDashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.StarredWidget;
import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** Dashboards, the projects that show them, and the widgets starred for a project's home page. */
public interface DashboardRepository {
    static DashboardRepository get() {
        return Repositories.get(DashboardRepository.class);
    }

    Optional<Dashboard> findById(Handle tx, int id);

    /** The dashboard, when the project shows it. */
    Optional<Dashboard> findApplied(Handle tx, UUID projectId, int dashboardId);

    List<Dashboard> findByOrganization(Handle tx, int organizationId);

    List<Dashboard> findByTemplate(Handle tx, String templateKey);

    /** In tab order. */
    List<Dashboard> findByProject(Handle tx, UUID projectId);

    int create(Handle tx, Dashboard dashboard);

    void update(Handle tx, Dashboard dashboard);

    void delete(Handle tx, int id);

    List<ProjectDashboard> findAssignmentsByProject(Handle tx, UUID projectId);

    List<ProjectDashboard> findAssignmentsByDashboard(Handle tx, int dashboardId);

    List<DashboardAssignment> findAssignmentsByOrganization(Handle tx, int organizationId);

    /** Does nothing when the project shows the dashboard already. */
    void assign(Handle tx, UUID projectId, int dashboardId, int position, Instant createdAt);

    default void assign(Handle tx, UUID projectId, int dashboardId, int position) {
        assign(tx, projectId, dashboardId, position, Instant.now());
    }

    void moveAssignment(Handle tx, int assignmentId, int position);

    void unassign(Handle tx, UUID projectId, int dashboardId);

    void unassignEverywhere(Handle tx, int dashboardId);

    /** The dashboards that hold a widget starred in the project. */
    List<Dashboard> findStarredDashboards(Handle tx, UUID projectId);

    /** Stars of dashboards the project still shows, in home page order. */
    List<StarredWidget> findStarred(Handle tx, UUID projectId);

    List<StarredWidget> findStarred(Handle tx, UUID projectId, int dashboardId);

    Optional<StarredWidget> findStarred(Handle tx, UUID projectId, int dashboardId, String widgetId);

    Optional<StarredWidget> findStarredById(Handle tx, UUID projectId, int id);

    void star(Handle tx, StarredWidget starred);

    void updateStarred(Handle tx, StarredWidget starred);

    void unstar(Handle tx, UUID projectId, int dashboardId, String widgetId);

    void unstarDashboard(Handle tx, UUID projectId, int dashboardId);

    void unstarDashboardEverywhere(Handle tx, int dashboardId);

    void unstarWidgetEverywhere(Handle tx, int dashboardId, String widgetId);
}
