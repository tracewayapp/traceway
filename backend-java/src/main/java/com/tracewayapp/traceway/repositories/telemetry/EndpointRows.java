package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.util.Slice;
import java.util.UUID;

/**
 * Rows of endpoints_v2 on their way into the store without an object for each of them. Stores the same as
 * {@link EndpointRepository#insert}.
 */
public interface EndpointRows extends AutoCloseable {
    /** What the rows that are added next share. */
    void in(String appVersion, String serverName);

    /** Adds the request that a span stands for. */
    void add(Row row, SpanRows.Row span);

    int count();

    /** Stores all rows or none, and does not take any more. */
    void insert();

    /** Gives the memory back that the rows were collected in. */
    @Override
    void close();

    /** What the request has beside its span, see {@link com.tracewayapp.traceway.models.telemetry.Endpoint}. */
    final class Row {
        public UUID id;
        public final Slice endpoint = new Slice();
        public int statusCode;
        public int bodySize;
        public final Slice clientIp = new Slice();
        public boolean isStream;
    }
}
