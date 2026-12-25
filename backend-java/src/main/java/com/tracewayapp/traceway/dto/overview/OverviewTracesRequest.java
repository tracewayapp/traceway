package com.tracewayapp.traceway.dto.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.telemetry.Period;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The traces that pass through the projects of an organization, page by page. Empty text and 0 do not narrow.
 *
 * @param projectIds the projects to read, all of them when empty
 * @param scope {@code across}, the default, for the traces through at least two projects, or {@code all}
 * @param throughProjectId keeps the traces through this project
 * @param status {@code ok} or {@code error}
 * @param orderBy {@code started}, the default, or {@code duration}; the latest or slowest come first
 */
public record OverviewTracesRequest(@Nullable List<UUID> projectIds, @JsonUnwrapped Period period, String scope,
        @Nullable UUID throughProjectId, String search, String serviceName, String traceId, String status, double minDurationMs,
        double maxDurationMs, String orderBy, @NotNull @Valid PageRequest pagination) {}
