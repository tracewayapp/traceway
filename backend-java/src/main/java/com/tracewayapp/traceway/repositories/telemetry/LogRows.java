package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;
import java.util.Map;

/**
 * Rows of log_records on their way into the store without an object for each of them, their texts and their attributes: those
 * are pieces of the upload they came in. Stores the same as {@link LogRecordRepository#insert}.
 */
public interface LogRows extends AutoCloseable {
    /** What the rows that are added next share. */
    void in(Scope scope);

    /** Adds the row, which can be filled with the next one afterwards. */
    void add(Row row);

    int count();

    /** Stores all rows or none, and does not take any more. */
    void insert();

    /** Gives the memory back that the rows were collected in. */
    @Override
    void close();

    record Scope(
            String serviceName,
            String resourceSchemaUrl,
            Map<String, String> resourceAttributes,
            String scopeSchemaUrl,
            String scopeName,
            String scopeVersion,
            Map<String, String> scopeAttributes) {}

    /** What a record has of its own, see {@link com.tracewayapp.traceway.models.telemetry.LogRecord}. */
    final class Row {
        /** Unsigned nanoseconds since the epoch. */
        public long time;
        /** Bytes, none for a record without. */
        public final Slice traceId = new Slice();
        public final Slice spanId = new Slice();
        public int traceFlags;
        public final Slice severityText = new Slice();
        public int severityNumber;
        public final Slice body = new Slice();
        public final TextPairs attributes = new TextPairs();
    }
}
