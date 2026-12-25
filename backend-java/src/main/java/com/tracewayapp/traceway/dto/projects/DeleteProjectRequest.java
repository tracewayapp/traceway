package com.tracewayapp.traceway.dto.projects;

import jakarta.validation.constraints.NotEmpty;

/** @param name of the project, which the person types to confirm */
public record DeleteProjectRequest(@NotEmpty String name) {}
