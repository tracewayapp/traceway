package com.tracewayapp.traceway.ops.moveover;

import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;

/** A row of the old exceptions table: {@code row.traceId()} holds the id of the endpoint, task or AI call it happened in. */
record LegacyException(ExceptionStackTrace row, String distributedTraceId) {}
