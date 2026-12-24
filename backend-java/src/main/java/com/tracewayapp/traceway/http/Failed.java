package com.tracewayapp.traceway.http;

import java.util.function.Supplier;

/**
 * Names the step an error stopped, as {@code traceway.NewStackTraceErrorf("failed to list dashboards: %w", err)} does. The
 * text is the title of the issue self-monitoring opens for a 500, so it has to say more than the driver's message.
 */
public final class Failed {
    private Failed() {}

    /** Runs a step whose errors read {@code failed to <step>: <error>}. A {@link Refusal} passes unchanged. */
    public static <T> T to(String step, Supplier<T> work) {
        try {
            return work.get();
        } catch (Refusal r) {
            throw r;
        } catch (RuntimeException e) {
            throw at("failed to " + step, e);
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
