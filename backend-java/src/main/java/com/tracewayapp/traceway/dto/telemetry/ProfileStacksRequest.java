package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * Adds a profile up by call stack.
 *
 * @param unit what the values are in, for the file a profile is downloaded as
 */
public record ProfileStacksRequest(@JsonUnwrapped ProfileSelection selection, String unit) {}
