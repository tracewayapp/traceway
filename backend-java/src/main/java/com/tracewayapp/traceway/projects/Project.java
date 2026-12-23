package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * {@code models.Project}, the row of {@code projects}. List fields are Go {@code StringSlice}s: null is a nil slice
 * (JSON {@code null}), stored as {@code "[]"}.
 */
public record Project(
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
        List<String> aiFlaggedLanguages) {

    /** The columns every project query selects, in this record's order. */
    public static final String COLUMNS = "id, name, token, framework, organization_id, created_at, source_map_token, "
            + "drop_healthy_healthchecks, healthcheck_paths, profile_label_allowlist, ai_flagged_terms, ai_flagged_languages";

    public Project withSourceMapToken(String sourceMap) {
        return new Project(id, name, token, framework, organizationId, createdAt, sourceMap, dropHealthyHealthchecks,
                healthcheckPaths, profileLabelAllowlist, aiFlaggedTerms, aiFlaggedLanguages);
    }

    /** {@code ToProjectWithBackendUrl}: role empty. */
    public ProjectView view(String backendUrl) {
        return ProjectView.of(this, backendUrl, "");
    }

    /**
     * {@code models.FrameworkUploadsBuildArtifacts}: browser source maps, Flutter symbols, Android mappings and iOS
     * dSYMs need an upload token, which such projects get when they are created.
     */
    public static boolean uploadsBuildArtifacts(String framework) {
        return switch (framework) {
            case "react", "svelte", "vuejs", "jquery", "flutter", "android", "ios" -> true;
            default -> false;
        };
    }
}
