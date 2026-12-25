package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * What a user may touch. Dashboards belong to an organization, so the role in the organization decides about the document and
 * the effective role in a project about where it is shown. Every method refuses by throwing.
 */
@Component
class DashboardAccess {
    private static final String READ_ONLY = "readonly";

    private final DashboardRepository dashboardRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;

    DashboardAccess(DashboardRepository dashboardRepository, OrganizationRepository organizationRepository,
            ProjectRepository projectRepository) {
        this.dashboardRepository = dashboardRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
    }

    /** The dashboard, when the user is a member of its organization. */
    Dashboard readable(int userId, int dashboardId) {
        return dashboardRepository.findById(dashboardId)
                .filter(dashboard -> isMember(userId, dashboard.organizationId()))
                .orElseThrow(() -> ApiException.notFound("Dashboard not found"));
    }

    Dashboard writable(int userId, int dashboardId) {
        Dashboard dashboard = readable(userId, dashboardId);
        requireOrganizationWrite(userId, dashboard.organizationId());
        return dashboard;
    }

    boolean isMember(int userId, int organizationId) {
        return !organizationRepository.getUserRole(organizationId, userId).isEmpty();
    }

    void requireMember(int userId, int organizationId) {
        if (!isMember(userId, organizationId)) {
            throw noOrganization();
        }
    }

    private static ApiException noOrganization() {
        return ApiException.notFound("Organization not found");
    }

    void requireOrganizationWrite(int userId, int organizationId) {
        String role = organizationRepository.getUserRole(organizationId, userId);
        if (role.isEmpty()) {
            throw noOrganization();
        }
        if (role.equals(READ_ONLY)) {
            throw ApiException.forbidden("You have read-only access to this organization");
        }
    }

    void requireProjectWrite(int userId, UUID projectId) {
        String role = projectRepository.getEffectiveRole(projectId, userId);
        if (role.isEmpty() || role.equals(READ_ONLY)) {
            throw ApiException.forbidden("You do not have write access to this project");
        }
    }
}
