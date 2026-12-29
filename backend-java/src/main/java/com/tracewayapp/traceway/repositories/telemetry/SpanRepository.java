package com.tracewayapp.traceway.repositories.telemetry;

import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** spans_v2. */
public interface SpanRepository {
    SpanInsert prepareInsert(List<SpanWrite> spans);

    /** Rows to fill for the project; null when the store takes them only as {@link SpanWrite}s. */
    default @Nullable SpanRows newRows(UUID projectId) {
        return null;
    }

    /** Stores spans of the native protocol, all of them or none. */
    default void insertNative(List<SpanWrite> spans) {
        SpanInsert insert = prepareInsert(spans);
        int refused = insert.write().run().size() + insert.rejected().size();
        if (refused > 0) {
            throw new IllegalStateException(refused + " native spans could not be stored");
        }
    }
}
