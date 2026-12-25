package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** @param limit how many functions, 0 for the usual number */
public record ProfileTopFunctionsRequest(@JsonUnwrapped ProfileSelection selection, int limit) {}
