package com.tracewayapp.traceway.repositories.telemetry;

import java.util.List;

/**
 * Separates the spans a store refuses before writing anything from the write itself, so the rows projected from refused
 * spans can be dropped while the write is still in flight.
 */
public record SpanInsert(List<SpanOwner> rejected, Write write) {
    /** Stores the remaining spans and returns any it had to drop while writing. */
    @FunctionalInterface
    public interface Write {
        List<SpanOwner> run();
    }

    public static final SpanInsert NOTHING = new SpanInsert(List.of(), List::of);
}
