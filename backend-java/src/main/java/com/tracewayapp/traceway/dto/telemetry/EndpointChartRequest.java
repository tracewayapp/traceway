package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import jakarta.validation.constraints.Pattern;
import java.util.Locale;

/**
 * The largest endpoints of a project over time.
 *
 * @param metricType {@code p50}, {@code p95}, {@code p99}, or anything else for the total time
 * @param intervalMinutes 0 for the usual interval
 */
public record EndpointChartRequest(
        @JsonUnwrapped Period period,
        String metricType,
        int intervalMinutes,
        String search,
        String rootFilter,
        @Pattern(regexp = EndpointListRequest.METHODS, message = EndpointListRequest.UNKNOWN_METHOD) String methodFilter) {
    public EndpointChartRequest {
        methodFilter = methodFilter.toUpperCase(Locale.ROOT);
    }

    public NameFilter filter() {
        return new NameFilter(search, rootFilter, methodFilter);
    }
}
