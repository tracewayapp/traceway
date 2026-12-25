package com.tracewayapp.traceway.dto.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.synthetics.CheckResponse;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The monitors of an organization. {@code partial} says that the results of a project could not be read. */
public record OverviewMonitorsResponse(List<Row> checks, boolean partial) {
    /** @param aggregates null for a monitor that did not run in the last 30 days */
    public record Row(@JsonUnwrapped CheckResponse check, String projectName, CheckResult.@Nullable Aggregates aggregates) {}
}
