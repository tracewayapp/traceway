package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A new dashboard.
 *
 * @param organizationId null for the one of the project that is open
 * @param definition null for a dashboard without widgets
 * @param applyToProjectIds the projects to show it in, null for the one that is open
 */
public record DashboardCreateRequest(@Nullable Integer organizationId, String name, String description,
        @Nullable RawJson definition, @Nullable List<UUID> applyToProjectIds) {}
