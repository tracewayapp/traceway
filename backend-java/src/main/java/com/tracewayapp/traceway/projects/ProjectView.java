package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** {@code models.ProjectWithBackendUrl}: a project as the dashboard API returns it. */
public record ProjectView(
        UUID id,
        String name,
        String token,
        String framework,
        Integer organizationId,
        Instant createdAt,
        @OmitEmpty String sourceMapToken,
        boolean dropHealthyHealthchecks,
        List<String> healthcheckPaths,
        List<String> profileLabelAllowlist,
        List<String> aiFlaggedTerms,
        List<String> aiFlaggedLanguages,
        String backendUrl,
        String role) {

    public static ProjectView of(Project p, String backendUrl, String role) {
        return new ProjectView(p.id(), p.name(), p.token(), p.framework(), p.organizationId(), p.createdAt(),
                p.sourceMapToken(), p.dropHealthyHealthchecks(), p.healthcheckPaths(), p.profileLabelAllowlist(),
                p.aiFlaggedTerms(), p.aiFlaggedLanguages(), backendUrl, role);
    }

    public ProjectView withBackendUrl(String url) {
        return new ProjectView(id, name, token, framework, organizationId, createdAt, sourceMapToken,
                dropHealthyHealthchecks, healthcheckPaths, profileLabelAllowlist, aiFlaggedTerms, aiFlaggedLanguages, url, role);
    }

    public ProjectView withRole(String r) {
        return new ProjectView(id, name, token, framework, organizationId, createdAt, sourceMapToken,
                dropHealthyHealthchecks, healthcheckPaths, profileLabelAllowlist, aiFlaggedTerms, aiFlaggedLanguages, backendUrl, r);
    }
}
