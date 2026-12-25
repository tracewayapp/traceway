package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import jakarta.validation.Valid;

/**
 * The tasks or AI traces of a project, one row for each name.
 *
 * @param rootFilter {@code root} for those that start a trace, {@code non_root} for the others, anything else for all
 */
public record RootListRequest(@Valid @JsonUnwrapped ListRequest list, String rootFilter) {
    public NameFilter filter() {
        return new NameFilter(list.search(), rootFilter, "");
    }
}
