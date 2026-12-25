package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.RoutePattern;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Checks what the signed-in user may do in the project or the organization of a request. */
@Component
class Membership {
    private static final String READ_ONLY = "Your role in this project is read-only, so write operations are not permitted."
            + " An organization owner or admin can change it in Settings > Team Members.";
    private static final Set<String> ADMINS = Set.of("owner", "admin");

    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final Db db;

    Membership(ProjectRepository projectRepository, OrganizationRepository organizationRepository, Db db) {
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
        this.db = db;
    }

    void requireProject(ApiRequest request) {
        UUID projectId = Caller.requestedProject(request);
        if (projectId == null) {
            throw ApiException.empty(400);
        }
        int userId = Caller.userId(request);
        if (!db.transaction(() -> projectRepository.userHasAccess(projectId, userId))) {
            throw ApiException.forbidden("Access denied");
        }
        request.setAttribute(Caller.PROJECT_ID, projectId);
    }

    void requireWrite(ApiRequest request) {
        UUID projectId = (UUID) request.getAttribute(Caller.PROJECT_ID);
        int userId = Caller.userId(request);
        String role = db.transaction(() -> projectRepository.getEffectiveRole(projectId, userId));
        if (role.isEmpty() || role.equals("readonly")) {
            throw ApiException.forbidden(READ_ONLY);
        }
    }

    void requireAdmin(ApiRequest request) {
        if (!ADMINS.contains(role(request))) {
            throw ApiException.forbidden("Admin or owner access required");
        }
    }

    void requireMember(ApiRequest request) {
        if (role(request).isEmpty()) {
            throw ApiException.forbidden("Organization membership required");
        }
    }

    private String role(ApiRequest request) {
        Integer organizationId = TextFormat.atoi(RoutePattern.variable(request, "organizationId"));
        if (organizationId == null) {
            throw ApiException.badRequest("Invalid organization ID");
        }
        int userId = Caller.userId(request);
        String role = db.transaction(() -> organizationRepository.getUserRole(organizationId, userId));
        request.setAttribute(Caller.ORGANIZATION_ID, organizationId);
        request.setAttribute(Caller.ORGANIZATION_ROLE, role);
        return role;
    }
}
