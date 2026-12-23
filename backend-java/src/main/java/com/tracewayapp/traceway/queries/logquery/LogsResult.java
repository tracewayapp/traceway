package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import java.util.List;

/** @param entries newest first unless the query ran forward */
public record LogsResult(List<Entry> entries, LogStats stats) {
    /** One line with its labels by kind. @param nanos since 1970 */
    public record Entry(long nanos, String line, Labels stream, Labels metadata, Labels parsed) {}
}
