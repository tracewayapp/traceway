package com.tracewayapp.traceway.telemetry.overview;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import java.util.function.Supplier;

/** Keeps one project that cannot be read from failing the overview of its organization, and remembers that one could not. */
final class Partial {
    private boolean partial;

    <T> T read(String span, String what, T fallback, Supplier<T> read) {
        try (TracedSpan _ = Monitoring.startSpan(span)) {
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
