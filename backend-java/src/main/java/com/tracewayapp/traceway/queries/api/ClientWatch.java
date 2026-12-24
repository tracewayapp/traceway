package com.tracewayapp.traceway.queries.api;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Cancels a query whose client went away. */
final class ClientWatch {
    /** Most queries end before the first look. */
    private static final long POLL_MILLIS = 250;
    private static final ScheduledExecutorService POLLS =
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("query-clients").factory());

    private final BooleanSupplier isGone;
    private final Interruption interruption;
    private boolean ended;

    private ClientWatch(BooleanSupplier isGone, Interruption interruption) {
        this.isGone = isGone;
        this.interruption = interruption;
    }

    /** Runs the query. {@code isGone} is never asked again once this returns: the connection then waits for the next request. */
    static <T> T during(BooleanSupplier isGone, Interruption interruption, Supplier<T> query) {
        ClientWatch watch = new ClientWatch(isGone, interruption);
        var polls = POLLS.scheduleWithFixedDelay(watch::poll, POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
        try {
            return query.get();
        } finally {
            polls.cancel(false);
            watch.end();
        }
    }

    private synchronized void poll() {
        if (!ended && isGone.getAsBoolean()) {
            ended = true;
            interruption.cancel();
        }
    }

    private synchronized void end() {
        ended = true;
    }
}
