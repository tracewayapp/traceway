package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.util.Locale;

/**
 * The endpoints of a project, one row for each.
 *
 * @param rootFilter {@code root} for those that start a trace, {@code non_root} for the others, anything else for all
 */
public record EndpointListRequest(
        @Valid @JsonUnwrapped ListRequest list,
        String rootFilter,
        @Pattern(regexp = METHODS, message = UNKNOWN_METHOD) String methodFilter) {
    static final String METHODS = "|GET|HEAD|POST|PUT|DELETE|CONNECT|OPTIONS|TRACE|PATCH";
    static final String UNKNOWN_METHOD = "methodFilter must be an HTTP method such as GET or POST";

    public EndpointListRequest {
        methodFilter = methodFilter.toUpperCase(Locale.ROOT);
    }

    public NameFilter filter() {
        return new NameFilter(list.search(), rootFilter, methodFilter);
    }
}
