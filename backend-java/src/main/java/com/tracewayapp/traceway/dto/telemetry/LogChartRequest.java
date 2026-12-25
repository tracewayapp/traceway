package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** Charts a number the selected logs carry in an attribute. */
public record LogChartRequest(@JsonUnwrapped LogSelection selection, Attribute attribute, int maxBuckets, int bins) {
    public LogChartRequest {
        attribute = attribute == null ? new Attribute("", "") : attribute;
    }

    /** {@code scope} is {@code resource}, {@code scope} or {@code log}. */
    public record Attribute(String scope, String key) {}
}
