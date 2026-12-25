package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * Charts a profile over time for each of the largest values of a dimension.
 *
 * @param dimension {@code app_version}, {@code server_name}, or {@code label:} and the name of a label
 * @param limit how many values, 0 for the usual number
 */
public record ProfileBreakdownRequest(@JsonUnwrapped ProfileSelection selection, int intervalMinutes, boolean normalize,
        String dimension, int limit) {}
