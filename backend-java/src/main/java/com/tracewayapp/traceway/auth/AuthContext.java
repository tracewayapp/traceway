package com.tracewayapp.traceway.auth;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.projects.Project;

import com.tracewayapp.traceway.util.Uuids;

import java.util.UUID;

/**
 * The values the auth middleware leaves on a request ({@code middleware.GetUserId}, {@code GetProjectId}, ...).
 */
public final class AuthContext {
    private AuthContext() {}

    public static final String USER_ID = "userId";
    public static final String USER_EMAIL = "userEmail";
    public static final String BEARER_IDENTITY = "bearerIdentity";
    public static final String PROJECT = "project";
    public static final String PROJECT_ID = "project_id";
    public static final String ORGANIZATION_ID = "organizationId";
    public static final String USER_ORG_ROLE = "userOrgRole";

    /** {@code GetUserId}: 0 when the request is not authenticated. */
    public static int userId(Ctx c) {
        Integer id = c.get(USER_ID);
        return id == null ? 0 : id;
    }

    public static String userEmail(Ctx c) {
        String e = c.get(USER_EMAIL);
        return e == null ? "" : e;
    }

    public static BearerIdentity identity(Ctx c) {
        return c.get(BEARER_IDENTITY);
    }

    /**
     * {@code GetProjectId}: set by {@code RequireProjectAccess}, {@code UseClientAuth} or {@code UseSourceMapAuth}.
     * Throws when none of them ran (Go answers that case with a 500).
     */
    public static UUID projectId(Ctx c) {
        UUID id = c.get(PROJECT_ID);
        if (id == null) {
            throw new IllegalStateException("projectId not found in context - ensure RequireProjectAccess middleware is applied");
        }
        return id;
    }

    /** The project {@code UseClientAuth} resolved from the ingest token. */
    public static Project project(Ctx c) {
        return c.get(PROJECT);
    }

    /** {@code GetOrganizationId}: set by RequireAdminAccess / RequireOrganizationAccess. */
    public static int organizationId(Ctx c) {
        Integer id = c.get(ORGANIZATION_ID);
        return id == null ? 0 : id;
    }

    public static String userOrgRole(Ctx c) {
        String r = c.get(USER_ORG_ROLE);
        return r == null ? "" : r;
    }

    /** {@code extractProjectId}: the {@code :projectId} path parameter, else {@code ?projectId=}; null when invalid. */
    public static UUID extractProjectId(Ctx c) {
        String s = c.param("projectId");
        if (s.isEmpty()) {
            s = c.query("projectId");
        }
        if (s.isEmpty()) {
            return null;
        }
        UUID id = Uuids.parse(s);
        return id == null || Uuids.isNil(id) ? null : id;
    }
}
