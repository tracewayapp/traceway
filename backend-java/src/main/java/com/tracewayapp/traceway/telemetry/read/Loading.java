package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/** The reads of a request handler: each is a span of its own, and a failure is reported with what was being read. */
public final class Loading {
    private Loading() {}

    /** @param failure goes in front of the message of what the store throws */
    public static <T> T of(String span, String failure, Supplier<T> read) {
        return of(Monitoring.startSpan(span), failure, read);
    }

    /** As {@link #of(String, String, Supplier)} within a span that is open already, and ends here. */
    public static <T> T of(TracedSpan span, String failure, Supplier<T> read) {
        try (span) {
            return read.get();
        } catch (TelemetryReadException e) {
            throw e.during(failure);
        }
    }

    /** The length of a time range as spans carry it. */
    public static long seconds(Instant from, Instant to) {
        Duration range = Duration.between(from, to);
        return (long) Math.rint(range.getSeconds() + range.getNano() / 1e9);
    }
}
