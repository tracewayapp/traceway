package com.tracewayapp.traceway.services.telemetry;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** The parent of every span of a trace. */
record SpanParents(Map<String, String> parentOf) {
    /** Far above any real trace; what is left is a walk nobody waits for. */
    private static final int MAX_DEPTH = 10_000;

    /** The spans above one, from its parent up. A loop in the data ends the walk. */
    Stream<String> above(String spanId) {
        Set<String> visited = new HashSet<>(Set.of(spanId));
        return Stream.iterate(parentOf.get(spanId), id -> id != null && visited.add(id), parentOf::get).limit(MAX_DEPTH);
    }
}
