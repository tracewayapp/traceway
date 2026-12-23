package com.tracewayapp.traceway.telemetry.overview;

import com.tracewayapp.traceway.config.Log;
import java.util.function.Supplier;

/** Keeps one project that cannot be read from failing the overview of its organization, and remembers that one could not. */
final class Partial {
    private boolean partial;

    <T> T read(String what, T fallback, Supplier<T> read) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            partial = true;
            Log.error("failed to load the " + what, e);
            return fallback;
        }
    }

    boolean isPartial() {
        return partial;
    }
}
