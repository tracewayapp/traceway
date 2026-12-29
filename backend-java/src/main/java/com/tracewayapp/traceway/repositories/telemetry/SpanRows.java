package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;

/**
 * Rows of spans_v2 on their way into the store without an object for each of them. Stores the same as
 * {@link SpanRepository#prepareInsert}.
 */
public interface SpanRows extends AutoCloseable {
    /** What the rows that are added next share. */
    void in(SpanContext context, String serviceName);

    /** Adds the row, which can be filled with the next one afterwards. */
    void add(Row row);

    int count();

    /** Whether the rows can be stored in one go, which those of too many days cannot. */
    boolean fits();

    /** Stores all rows or none, and does not take any more. */
    void insert();

    /** Gives the memory back that the rows were collected in. */
    @Override
    void close();

    /** A span as it was sent, with valid ids and a start that can be stored. It has no events and no links. */
    final class Row {
        public final Slice traceId = new Slice();
        public final Slice spanId = new Slice();
        /** Empty for a root. */
        public final Slice parentSpanId = new Slice();
        public final Slice name = new Slice();
        public int kind;
        public int statusCode;
        public final Slice statusMessage = new Slice();
        /** Unsigned nanoseconds since the epoch, as is the end. */
        public long start;
        public long end;
        public final Slice traceState = new Slice();
        public int flags;
        public int droppedAttributes;
        public int droppedEvents;
        public int droppedLinks;
        /** As {@link AttributeText#strings} has them. */
        public final TextPairs attributes = new TextPairs();
        /** The span as OTLP protobuf. */
        public final Slice payload = new Slice();

        public long duration() {
            return SpanTimes.duration(start, end);
        }
    }
}
