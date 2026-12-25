package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;

/** The logs of a project, page by page. */
public record LogListRequest(
        @JsonUnwrapped LogSelection selection,
        @Nullable FilterSuggestion suggest,
        String orderBy,
        String sortDirection,
        @NotNull @Valid LogPage pagination) {

    /** As {@link PageRequest}, but logs are short enough for longer pages. */
    public record LogPage(@Min(1) long page, @Min(1) @Max(500) int pageSize) {}

    public PageRequest page() {
        return new PageRequest(pagination.page, pagination.pageSize);
    }

    public SortOrder order() {
        return new SortOrder(orderBy, sortDirection);
    }
}
