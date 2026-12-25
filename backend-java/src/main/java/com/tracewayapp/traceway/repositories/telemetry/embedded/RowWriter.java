package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import java.util.List;

/** How an embedded telemetry store takes new rows in bulk. */
@FunctionalInterface
public interface RowWriter {
    /** Stores the rows and returns those it had to leave out; throws {@link TelemetryWriteException} when it stored none. */
    <T> List<T> write(TableRows<T> table, List<T> rows);

    /** For a table where a missing row must not go unnoticed. */
    default <T> void writeAll(TableRows<T> table, List<T> rows) {
        List<T> dropped = write(table, rows);
        if (!dropped.isEmpty()) {
            throw new IllegalStateException(table.table() + " insert: dropped " + dropped.size() + " of " + rows.size() + " rows");
        }
    }
}
