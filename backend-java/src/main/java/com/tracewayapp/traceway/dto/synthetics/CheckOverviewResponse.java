package com.tracewayapp.traceway.dto.synthetics;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The monitors of a project and how they did over a range. */
public record CheckOverviewResponse(List<Row> checks) {
    /** @param aggregates null for a monitor without results in the range */
    public record Row(@JsonUnwrapped CheckResponse check, CheckResult.@Nullable Aggregates aggregates) {}
}
