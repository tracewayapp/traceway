package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.services.projects.ProjectCache;
import com.tracewayapp.traceway.web.ApiRequest;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/** Finds the project of an ingest or upload token. Both are asked for with every upload, so they come from memory. */
@Component
class ProjectTokens {
    private final ProjectCache projectCache;

    ProjectTokens(ProjectCache projectCache) {
        this.projectCache = projectCache;
    }

    void requireIngestToken(ApiRequest request) {
        Project project = require(request, projectCache::getByToken);
        Monitoring.setAttribute("project_id", project.id());
        if (project.organizationId() != null) {
            Monitoring.setAttribute("organization_id", project.organizationId());
        }
    }

    void requireUploadToken(ApiRequest request) {
        require(request, projectCache::getBySourceMapToken);
    }

    private static Project require(ApiRequest request, Function<String, Project> projects) {
        Project project = projects.apply(Authentication.bearer(request));
        if (project == null) {
            throw ApiException.empty(401);
        }
        Caller.set(request, project);
        return project;
    }
}
