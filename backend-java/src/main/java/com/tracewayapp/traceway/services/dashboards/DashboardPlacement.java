package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.ProjectDashboard;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Where a dashboard goes: the organization it belongs to and the projects that show it. A request may name them; what it
 * leaves out comes from the project the user has open, which is null when the page did not say.
 */
@Component
class DashboardPlacement {
    private final DashboardRepository dashboardRepository;
    private final ProjectRepository projectRepository;
    private final DashboardAccess dashboardAccess;

    DashboardPlacement(DashboardRepository dashboardRepository, ProjectRepository projectRepository,
            DashboardAccess dashboardAccess) {
        this.dashboardRepository = dashboardRepository;
        this.projectRepository = projectRepository;
        this.dashboardAccess = dashboardAccess;
    }

    /** The organization a new dashboard belongs to, which the user may write in. */
    int organization(int userId, @Nullable Integer named, @Nullable UUID openProject) {
        int organizationId = named != null ? named : organizationOf(openProject);
        dashboardAccess.requireOrganizationWrite(userId, organizationId);
        return organizationId;
    }

    private int organizationOf(@Nullable UUID projectId) {
        Project project = find(projectId);
        if (project == null || project.organizationId() == null) {
            throw ApiException.invalid("An organization is required.");
        }
        return project.organizationId();
    }

    private @Nullable Project find(@Nullable UUID projectId) {
        return projectId == null ? null : projectRepository.findById(projectId).orElse(null);
    }

    /** The projects a new dashboard is shown in. */
    static List<UUID> projects(@Nullable List<UUID> named, @Nullable UUID openProject) {
        if (named != null) {
            return named;
        }
        return openProject == null ? List.of() : List.of(openProject);
    }

    /** Shows the dashboard as the last tab of each project that does not show it yet. */
    void show(int userId, Dashboard dashboard, Collection<@Nullable UUID> projectIds) {
        for (UUID projectId : projectIds) {
            Project project = find(projectId);
            if (project == null || project.organizationId() == null || project.organizationId() != dashboard.organizationId()) {
                throw ApiException.invalid("All projects must belong to the dashboard's organization.");
            }
            dashboardAccess.requireProjectWrite(userId, projectId);
            List<ProjectDashboard> shown = dashboardRepository.findAssignmentsByProject(projectId);
            if (shown.stream().noneMatch(assignment -> assignment.dashboardId() == dashboard.id())) {
                dashboardRepository.assign(projectId, dashboard.id(), nextPosition(shown));
            }
        }
    }

    /** Behind the last tab, and never in front of the first. */
    static int nextPosition(List<ProjectDashboard> shown) {
        return Math.max(0, shown.stream().mapToInt(assignment -> assignment.position() + 1).max().orElse(0));
    }

    /** Takes the dashboard, and the stars of its widgets, out of a project. */
    void hide(int userId, Dashboard dashboard, UUID projectId) {
        dashboardAccess.requireProjectWrite(userId, projectId);
        dashboardRepository.unstarDashboard(projectId, dashboard.id());
        dashboardRepository.unassign(projectId, dashboard.id());
    }
}
