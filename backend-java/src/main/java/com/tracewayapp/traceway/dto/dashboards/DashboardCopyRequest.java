package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Where a copy of a dashboard goes.
 *
 * @param organizationId null for the one of the original
 * @param name empty for the name of the original
 */
public record DashboardCopyRequest(@Nullable Integer organizationId, String name, @Nullable List<UUID> applyToProjectIds) {}
