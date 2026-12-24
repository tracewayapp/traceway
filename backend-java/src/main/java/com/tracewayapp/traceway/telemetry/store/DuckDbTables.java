package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import java.util.UUID;

/** The tables that have a column more in DuckDB than in SQLite. */
public final class DuckDbTables {
    private DuckDbTables() {}

    /** A column of its own is much cheaper to read than a tag. */
    static final TableRows<MetricPoint> METRIC_POINTS = EmbeddedTables.METRIC_POINTS.with("server_name",
            point -> point.tags() == null ? "" : point.tags().getOrDefault("server_name", ""));

    static final TableRows<SpanRow> SPANS = EmbeddedSpanRepository.SPANS.with("trace_key",
            row -> traceKey(row.span().projectId(), row.span().traceId()));

    /** The one indexed column of spans_v2, so it covers project and trace together. */
    public static String traceKey(UUID projectId, String traceId) {
        return projectId + ":" + traceId;
    }
}
