package com.tracewayapp.traceway.repositories.telemetry;

import java.util.List;

/** spans_v2. */
public interface SpanRepository {
    SpanInsert prepareInsert(List<SpanWrite> spans);

    /** Stores spans of the native protocol, all of them or none. */
    default void insertNative(List<SpanWrite> spans) {
        SpanInsert insert = prepareInsert(spans);
        int refused = insert.write().run().size() + insert.rejected().size();
        if (refused > 0) {
            throw new IllegalStateException(refused + " native spans could not be stored");
        }
    }
}
