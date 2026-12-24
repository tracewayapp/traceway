package com.tracewayapp.traceway.auth;

import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.UUID;
import java.util.function.Predicate;

/**
 * The access checks that follow {@link AppAuth#authenticate}: project membership, write role, organization admin
 * and organization membership ({@code require_*_access.middleware.go}).
 */
@Singleton
public final class Access {
    static final String READ_ONLY = "Your role in this project is read-only, so write operations are not permitted. An organization owner or admin can change it in Settings > Team Members.";

    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final Db db;

    @Inject
    Access(ProjectRepository projectRepository, OrganizationRepository organizationRepository, Db db) {
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
        this.db = db;
    }

    /** {@code RequireProjectAccess}: membership of the project's organization; sets the project id. */
    public void requireProject(Ctx c) throws Exception {
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            c.abortWithStatus(401);
            return;
        }
        UUID projectId = AuthContext.extractProjectId(c);
        if (projectId == null) {
            c.abortWithStatus(400);
            return;
        }
        boolean access;
        try {
            access = db.transaction(tx -> projectRepository.userHasAccess(tx, projectId, userId));
        } catch (RuntimeException e) {
            c.abortWithError(500, e);
            return;
        }
        if (!access) {
            c.abortWithStatusJson(403, GoJson.error("Access denied"));
            return;
        }
        c.set(AuthContext.PROJECT_ID, projectId);
        c.next();
    }

    /** {@code RequireWriteAccess}: the effective project role is not readonly. */
    public void requireWrite(Ctx c) throws Exception {
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            c.abortWithStatus(401);
            return;
        }
        UUID projectId = AuthContext.extractProjectId(c);
        if (projectId == null) {
            c.abortWithStatus(400);
            return;
        }
        String role;
        try {
            role = db.transaction(tx -> projectRepository.getEffectiveRole(tx, projectId, userId));
        } catch (RuntimeException e) {
            c.abortWithError(500, new IllegalStateException("failed to resolve effective role: " + e.getMessage(), e));
            return;
        }
        if (role.equals("readonly") || role.isEmpty()) {
            c.abortWithStatusJson(403, GoJson.error(READ_ONLY));
            return;
        }
        c.next();
    }

    /** {@code RequireAdminAccess}: owner or admin of {@code :organizationId}. */
    public void requireAdmin(Ctx c) throws Exception {
        requireRole(c, role -> role.equals("owner") || role.equals("admin"), "Admin or owner access required");
    }

    /** {@code RequireOrganizationAccess}: any role in {@code :organizationId}. */
    public void requireOrganization(Ctx c) throws Exception {
        requireRole(c, role -> !role.isEmpty(), "Organization membership required");
    }

    private void requireRole(Ctx c, Predicate<String> permitted, String denial) throws Exception {
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            throw HttpException.empty(401);
        }
        Integer organizationId = GoFormat.atoi(c.param("organizationId"));
        if (organizationId == null) {
            throw HttpException.badRequest("Invalid organization ID");
        }
        String role;
        try {
            role = db.transaction(tx -> organizationRepository.getUserRole(tx, organizationId, userId));
        } catch (RuntimeException e) {
            throw Failed.at("Failed to check permissions", e);
        }
        if (!permitted.test(role)) {
            throw HttpException.forbidden(denial);
        }
        c.set(AuthContext.ORGANIZATION_ID, organizationId);
        c.set(AuthContext.USER_ORG_ROLE, role);
        c.next();
    }
}
