package com.tracewayapp.traceway.dto.projects;

import jakarta.validation.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

/** @param organizationId where the project goes; the organization of the current project when absent */
public record CreateProjectRequest(String name, @NotEmpty String framework, @Nullable Integer organizationId) {}
