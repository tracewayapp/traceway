package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** Charts how many logs there are of each level. */
public record LogHistogramRequest(@JsonUnwrapped LogSelection selection, int maxBuckets) {}
