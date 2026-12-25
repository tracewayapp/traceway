package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/**
 * What every list of telemetry is asked with: a time range, a text to search for, an order and a page. A list that can be
 * narrowed further has a request of its own, which holds this one {@code @JsonUnwrapped} beside its filters.
 */
public record ListRequest(
        @JsonUnwrapped Period period,
        String search,
        String orderBy,
        String sortDirection,
        @NotNull @Valid PageRequest pagination) {
    public Window window(UUID projectId) {
        return period.window(projectId);
    }

    public SortOrder order() {
        return new SortOrder(orderBy, sortDirection);
    }

    public Page.Request page() {
        return pagination.toPage();
    }
}
