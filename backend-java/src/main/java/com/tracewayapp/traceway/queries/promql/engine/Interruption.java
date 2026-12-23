package com.tracewayapp.traceway.queries.promql.engine;

import java.time.Duration;

/** What ends a query early: its deadline, or a client that went away. */
public final class Interruption {
    private final long deadline;
    private volatile boolean canceled;

    private Interruption(long deadline) {
        this.deadline = deadline;
    }

    public static Interruption after(Duration timeout) {
        return new Interruption(System.nanoTime() + timeout.toNanos());
    }

    public void cancel() {
        canceled = true;
    }

    public boolean isCanceled() {
        return canceled;
    }

    public boolean isExpired() {
        return System.nanoTime() - deadline >= 0;
    }

    /** Nanoseconds until the deadline, negative once it has passed. */
    public long remaining() {
        return deadline - System.nanoTime();
    }

    /** Throws when the query should stop; {@code where} names what it was doing. */
    public void check(String where) {
        if (canceled) {
            throw new QueryException(QueryException.Kind.CANCELED, "query was canceled in " + where);
        }
        if (isExpired()) {
            throw new QueryException(QueryException.Kind.TIMEOUT, "query timed out in " + where);
        }
    }
}
