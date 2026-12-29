package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;

/**
 * Rows of metric_points on their way into the store without an object for each of them. Stores the same as
 * {@link MetricPointRepository#insert}.
 */
public interface MetricPointRows extends AutoCloseable {
    /** Adds the row, which can be filled with the next one afterwards. */
    void add(Row row);

    int count();

    /** Stores all rows or none, and does not take any more. */
    void insert();

    /** Gives the memory back that the rows were collected in. */
    @Override
    void close();

    /** See {@link com.tracewayapp.traceway.models.telemetry.MetricPoint}. */
    final class Row {
        public final Slice name = new Slice();
        public double value;
        public final TextPairs tags = new TextPairs();
        /** Unsigned nanoseconds since the epoch. */
        public long time;
    }
}
