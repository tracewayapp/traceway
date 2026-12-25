package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A dashboard exported from Grafana to convert, and where it goes: null for the project that is open. */
public record GrafanaImportRequest(@Nullable Integer organizationId, @NotNull RawJson grafana,
        @Nullable List<UUID> applyToProjectIds) {}
