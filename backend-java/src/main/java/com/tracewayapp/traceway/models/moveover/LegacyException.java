package com.tracewayapp.traceway.models.moveover;

import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;

/** A row of the old exceptions table: {@code row.traceId()} holds the id of the endpoint, task or AI call it happened in. */
public record LegacyException(ExceptionStackTrace row, String distributedTraceId) {}
