package com.tracewayapp.traceway.services.moveover;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Ends the work of every worker of a pass: when the server stops, or with the first failure of one of them. */
final class Cancellation {
    private final BooleanSupplier stopping;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    Cancellation(BooleanSupplier stopping) {
        this.stopping = stopping;
    }

    void fail(Throwable cause) {
        failure.compareAndSet(null, cause);
    }

    boolean requested() {
        return failure.get() != null || stopping.getAsBoolean();
    }

    /** @throws CancellationException when the work should end */
    void check() {
        if (requested()) {
            throw new CancellationException("the move-over was stopped");
        }
    }

    /** Ends the pass the way its first failure did. */
    void rethrow() {
        switch (failure.get()) {
            case null -> check();
            case RuntimeException e -> throw e;
            case Error e -> throw e;
            case Throwable e -> throw new IllegalStateException(e);
        }
    }
}
