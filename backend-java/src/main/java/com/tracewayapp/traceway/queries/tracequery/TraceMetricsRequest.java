package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * A TraceQL metrics query over a project's spans. A range query has samples at the start and every step after it up to the end;
 * each covers the spans that started in the step before it.
 *
 * @param step null or zero for an instant query, whose one sample at the end covers the whole range
 * @param interruption the caller's deadline, or null; a query never runs longer than 30 seconds
 */
public record TraceMetricsRequest(
    UUID projectId, TraceqlQuery query, Instant start, Instant end, Duration step, Interruption interruption
) {}
