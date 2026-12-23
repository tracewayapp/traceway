package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * A log query over a project's logs.
 *
 * @param start inclusive, and {@code end} exclusive, as in Loki
 * @param limit of the lines returned, zero for {@link LogQuery#DEFAULT_LIMIT}
 * @param interval the least time between two lines returned, zero for all
 * @param forward oldest lines first
 */
public record LogsRequest(
    UUID projectId, LoggedLines query, Instant start, Instant end, int limit, Duration interval, boolean forward,
    Interruption interruption
) {}
