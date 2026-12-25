package com.tracewayapp.traceway.models.projects;

import com.tracewayapp.traceway.util.Uuids;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An app or a service that sends telemetry.
 *
 * @param token          what it sends its telemetry with
 * @param sourceMapToken what its build uploads source maps and symbols with, if it does
 */
public record Project(UUID id, String name, String token, String framework, @Nullable Integer organizationId, Instant createdAt,
        @Nullable String sourceMapToken, boolean dropHealthyHealthchecks, @Nullable List<String> healthcheckPaths,
        @Nullable List<String> profileLabelAllowlist, @Nullable List<String> aiFlaggedTerms,
        @Nullable List<String> aiFlaggedLanguages) {

    /** The columns every project query selects, in this record's order. */
    public static final String COLUMNS = "id, name, token, framework, organization_id, created_at, source_map_token, "
            + "drop_healthy_healthchecks, healthcheck_paths, profile_label_allowlist, ai_flagged_terms, ai_flagged_languages";

    private static final List<String> DEFAULT_LANGUAGES = List.of("en");

    /** A project to be saved, with the settings each starts with. An empty upload token is none. */
    public static Project create(String name, String framework, int organizationId, String token, String sourceMapToken) {
        return new Project(Uuids.random(), name, token, framework, organizationId, Instant.now(),
                sourceMapToken.isEmpty() ? null : sourceMapToken, true, null, List.of(), List.of(), DEFAULT_LANGUAGES);
    }

    public Project withSourceMapToken(String other) {
        return new Project(id, name, token, framework, organizationId, createdAt, other, dropHealthyHealthchecks,
                healthcheckPaths, profileLabelAllowlist, aiFlaggedTerms, aiFlaggedLanguages);
    }

    /** Whether builds upload what makes stack traces readable: browser source maps, Flutter symbols, mappings and dSYMs. */
    public static boolean uploadsBuildArtifacts(String framework) {
        return switch (framework) {
            case "react", "svelte", "vuejs", "jquery", "flutter", "android", "ios" -> true;
            default -> false;
        };
    }
}
