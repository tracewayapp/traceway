package com.tracewayapp.traceway.queries.tracequery;

import java.time.Duration;

/** Evaluates TraceQL over Traceway's spans. */
public final class TraceQuery {
    public static final Duration MAX_RANGE = Duration.ofHours(721);
    /** In bytes of UTF-8. */
    public static final int MAX_QUERY_LENGTH = 16 << 10;

    private TraceQuery() {}
}
