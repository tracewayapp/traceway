package com.tracewayapp.traceway.dto.projects;

import jakarta.validation.constraints.NotEmpty;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The settings of a project; those that are absent stay as they are. */
public record UpdateProjectRequest(@NotEmpty String name, @NotEmpty String framework, @Nullable Boolean dropHealthyHealthchecks,
        @Nullable List<String> healthcheckPaths, @Nullable List<String> profileLabelAllowlist,
        @Nullable List<String> aiFlaggedTerms, @Nullable List<String> aiFlaggedLanguages) {}
