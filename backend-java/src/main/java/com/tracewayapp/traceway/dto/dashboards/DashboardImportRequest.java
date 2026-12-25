package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Exported dashboards to take in.
 *
 * @param organizationId null for the one of the project that is open
 * @param mode {@code upsert} replaces a dashboard of the same name, {@code create} (or nothing) adds another
 * @param data a {@link DashboardDocument} or a {@link DashboardBundle}
 * @param applyToProjectIds the projects to show them in, null for the one that is open
 */
public record DashboardImportRequest(@Nullable Integer organizationId, String mode, @NotNull RawJson data,
        @Nullable List<UUID> applyToProjectIds) {}
