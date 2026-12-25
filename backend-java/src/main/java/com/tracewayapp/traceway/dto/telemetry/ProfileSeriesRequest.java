package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * Charts a profile over time.
 *
 * @param normalize divides by the length of an interval
 */
public record ProfileSeriesRequest(@JsonUnwrapped ProfileSelection selection, int intervalMinutes, boolean normalize) {}
