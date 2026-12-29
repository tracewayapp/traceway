package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.util.Slice;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The ids of the spans of an export, to find the few that matter to one another. */
final class SpanIds {
    /** The trace id in two halves and the span id. */
    private static final int EACH = 3;

    private long[] ids = new long[EACH * 256];
    private int used;
    private final Set<UUID> traces = new HashSet<>();
    private final List<Id> parents = new ArrayList<>();

    private record Id(long traceHigh, long traceLow, long span) {
        static Id of(Slice traceId, Slice spanId) {
            return new Id(WireReader.bits(traceId.bytes(), traceId.offset()),
                    WireReader.bits(traceId.bytes(), traceId.offset() + Long.BYTES),
                    WireReader.bits(spanId.bytes(), spanId.offset()));
        }
    }

    void add(Slice traceId, Slice spanId) {
        if (used == ids.length) {
            ids = Arrays.copyOf(ids, 2 * used);
        }
        ids[used++] = WireReader.bits(traceId.bytes(), traceId.offset());
        ids[used++] = WireReader.bits(traceId.bytes(), traceId.offset() + Long.BYTES);
        ids[used++] = WireReader.bits(spanId.bytes(), spanId.offset());
    }

    /** Asks for spans of the trace. */
    void watch(Slice traceId) {
        Id id = Id.of(traceId, traceId);
        traces.add(new UUID(id.traceHigh(), id.traceLow()));
    }

    /** Asks for this one span. */
    void watch(Slice traceId, Slice spanId) {
        parents.add(Id.of(traceId, spanId));
    }

    /** Whether a span that was asked for is among those that were added. */
    boolean haveWatched() {
        if (traces.isEmpty() && parents.isEmpty()) {
            return false;
        }
        Set<Id> all = HashSet.newHashSet(parents.isEmpty() ? 0 : used / EACH);
        for (int i = 0; i < used; i += EACH) {
            if (!traces.isEmpty() && traces.contains(new UUID(ids[i], ids[i + 1]))) {
                return true;
            }
            if (!parents.isEmpty()) {
                all.add(new Id(ids[i], ids[i + 1], ids[i + 2]));
            }
        }
        return parents.stream().anyMatch(all::contains);
    }
}
