package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import java.util.function.Supplier;

/**
 * Names the step an error stopped, as {@code traceway.NewStackTraceErrorf("failed to list dashboards: %w", err)} does. The
 * text is the title of the issue self-monitoring opens for a 500, so it has to say more than the driver's message.
 */
public final class Failed {
    private Failed() {}

    /** Runs a step whose errors read {@code failed to <step>: <error>}. A {@link HttpException} passes unchanged. */
    public static <T> T to(String step, Supplier<T> work) {
        return named("failed to " + step, work);
    }

    /** Runs a step within a span of its own; its errors read {@code <what>: <error>}. */
    public static <T> T within(String span, String what, Supplier<T> work) {
        return within(Monitoring.startSpan(span), what, work);
    }

    /** As {@link #within(String, String, Supplier)} for a span that is open already, and ends here. */
    public static <T> T within(TracedSpan span, String what, Supplier<T> work) {
        try (span) {
            return named(what, work);
        }
    }

    /** A {@link HttpException} and a passed deadline are for a caller that answers them, not failures. */
    private static <T> T named(String what, Supplier<T> work) {
        try {
            return work.get();
        } catch (HttpException | DeadlineExceededException e) {
            throw e;
        } catch (RuntimeException e) {
            throw at(what, e);
        }
    }

    public static void to(String step, Runnable work) {
        to(step, () -> {
            work.run();
            return null;
        });
    }

    /** The error to throw for {@code error}, with {@code what} in front of its message. */
    public static IllegalStateException at(String what, Exception error) {
        return new IllegalStateException(what + ": " + error.getMessage(), error);
    }
}
