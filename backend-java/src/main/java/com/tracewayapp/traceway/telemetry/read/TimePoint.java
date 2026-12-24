package com.tracewayapp.traceway.telemetry.read;

import java.time.Instant;
import java.util.List;

/** One value of a time series ({@code models.TimeSeriesPoint}). */
public record TimePoint(Instant timestamp, double value) {
    /** The rows of a query with the columns {@code bucket}, in Unix seconds, and {@code value}. */
    static List<TimePoint> read(EmbeddedSql embeddedSql, Sql query) {
        return embeddedSql.list(query, row -> new TimePoint(EmbeddedDialect.bucketTime(row), row.decimal("value")));
    }
}
