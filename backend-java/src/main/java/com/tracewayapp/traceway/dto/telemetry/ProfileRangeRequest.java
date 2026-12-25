package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** One type of profile of a service, to find what it can be narrowed to. */
public record ProfileRangeRequest(@JsonUnwrapped Period period, String serviceName, String type) {}
