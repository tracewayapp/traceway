package com.tracewayapp.traceway.dto.projects;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.projects.UserProject;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A project as the dashboard shows it. Who may only read a project does not get its tokens.
 *
 * @param backendUrl where SDKs reach this server
 * @param role       what the caller may do in the project; empty where the endpoint does not say
 */
public record ProjectResponse(UUID id, String name, String token, String framework, @Nullable Integer organizationId,
        Instant createdAt, @OmitEmpty @Nullable String sourceMapToken, boolean dropHealthyHealthchecks,
        @Nullable List<String> healthcheckPaths, @Nullable List<String> profileLabelAllowlist,
        @Nullable List<String> aiFlaggedTerms, @Nullable List<String> aiFlaggedLanguages, String backendUrl, String role) {
    private static final String HIDDEN_TOKEN = "read-only-hidden-token";

    public static ProjectResponse of(Project project, String role, String backendUrl) {
        boolean readOnly = role.equals("readonly");
        return new ProjectResponse(project.id(), project.name(), readOnly ? HIDDEN_TOKEN : project.token(), project.framework(),
                project.organizationId(), project.createdAt(), readOnly ? null : project.sourceMapToken(),
                project.dropHealthyHealthchecks(), project.healthcheckPaths(), project.profileLabelAllowlist(),
                project.aiFlaggedTerms(), project.aiFlaggedLanguages(), backendUrl, role);
    }

    public static ProjectResponse of(UserProject project, String backendUrl) {
        return of(project.project(), project.role(), backendUrl);
    }

    public static List<ProjectResponse> listOf(List<UserProject> projects, String backendUrl) {
        return projects.stream().map(project -> of(project, backendUrl)).toList();
    }
}
