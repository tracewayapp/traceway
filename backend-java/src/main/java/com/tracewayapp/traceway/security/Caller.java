package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.util.Uuids;
import com.tracewayapp.traceway.web.RoutePattern;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;

/** What the credential and the path of a request say about who calls and on what, kept on the request. */
public final class Caller {
    private static final String PREFIX = Caller.class.getName() + ".";
    static final String USER_ID = PREFIX + "userId";
    static final String IDENTITY = PREFIX + "identity";
    static final String PROJECT = PREFIX + "project";
    static final String PROJECT_ID = PREFIX + "projectId";
    static final String ORGANIZATION_ID = PREFIX + "organizationId";
    static final String ORGANIZATION_ROLE = PREFIX + "organizationRole";
    static final String RUNNER = PREFIX + "runner";

    private Caller() {}

    /** Zero when nobody is signed in. */
    static int userId(HttpServletRequest request) {
        return request.getAttribute(USER_ID) instanceof Integer id ? id : 0;
    }

    /** The project an ingest or upload token names, null for any other credential. */
    public static Project project(HttpServletRequest request) {
        return (Project) request.getAttribute(PROJECT);
    }

    static void set(HttpServletRequest request, Project project) {
        request.setAttribute(PROJECT, project);
        request.setAttribute(PROJECT_ID, project.id());
    }

    /** The project a request is about, from its path or its query; null when that is missing or no id. */
    static UUID requestedProject(HttpServletRequest request) {
        String text = RoutePattern.variable(request, "projectId");
        if (text.isEmpty()) {
            text = request.getParameter("projectId");
        }
        UUID id = text == null || text.isEmpty() ? null : Uuids.parse(text);
        return id == null || Uuids.isNil(id) ? null : id;
    }
}
