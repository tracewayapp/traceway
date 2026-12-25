package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** Which types of profiles a service sent. */
public record ProfileTypesRequest(@JsonUnwrapped Period period, String serviceName) {}
