package com.tracewayapp.traceway.dto.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.telemetry.LogSelection;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The logs of an organization, page by page, newest first unless {@code sortDirection} is {@code asc}.
 *
 * @param projectIds the projects to read, all of them when empty
 * @param suggest asks for what the logs can be filtered by instead
 */
public record OverviewLogsRequest(@Nullable List<UUID> projectIds, @JsonUnwrapped LogSelection selection,
        @Nullable FilterSuggestion suggest, String sortDirection, @NotNull @Valid PageRequest pagination) {
    public SortOrder order() {
        return new SortOrder("timestamp", sortDirection);
    }
}
