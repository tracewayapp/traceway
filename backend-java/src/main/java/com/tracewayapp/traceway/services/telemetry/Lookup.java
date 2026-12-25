package com.tracewayapp.traceway.services.telemetry;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Finds one record by its id. */
final class Lookup {
    private Lookup() {}

    /**
     * Looks near the time the client gives, then everywhere: the time only makes the lookup cheap, and a wrong one must not
     * hide the record.
     */
    static <T> Optional<T> near(@Nullable Instant at, Function<@Nullable Instant, Optional<T>> find) {
        Optional<T> found = find.apply(at);
        return found.isEmpty() && at != null ? find.apply(null) : found;
    }
}
