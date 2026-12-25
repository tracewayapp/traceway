package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** A request a browser session made, with the attributes its timeline row shows. */
public record SessionRequest(String traceId, String spanId, String name, Instant startTime, long duration, int statusCode,
                      String method, String url, String httpStatus, String errorType) {}
