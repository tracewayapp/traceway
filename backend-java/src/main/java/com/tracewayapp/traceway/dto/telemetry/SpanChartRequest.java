package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * Charts a number of the selected spans.
 *
 * @param attribute empty for the duration in milliseconds
 */
public record SpanChartRequest(@JsonUnwrapped SpanSelection selection, String attribute, int maxBuckets, int bins) {}
