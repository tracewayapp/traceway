package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Where a template is installed.
 *
 * @param organizationId null for the one of the project that is open
 * @param projectIds the projects to show the dashboard in, null for the one that is open
 */
public record TemplateInstallRequest(@Nullable Integer organizationId, @Nullable List<UUID> projectIds) {}
