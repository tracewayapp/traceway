package com.tracewayapp.traceway.queries.promql.engine;

import java.time.Duration;

/** What ends a query early: its deadline, or a client that went away. */
public final class Interruption {
    private final long deadline;
    private final Interruption outer;
    private volatile boolean canceled;

    private Interruption(long deadline, Interruption outer) {
        this.deadline = deadline;
        this.outer = outer;
    }

    public static Interruption after(Duration timeout) {
        return new Interruption(System.nanoTime() + timeout.toNanos(), null);
    }

    /** For work without a deadline of its own, which only a client that leaves ends; a day stands for no limit. */
    public static Interruption untilCanceled() {
        return after(Duration.ofDays(1));
    }

    /** Ends with this one, or after the timeout when that is sooner. */
    public Interruption within(Duration timeout) {
        return new Interruption(System.nanoTime() + Math.min(timeout.toNanos(), remaining()), this);
    }

    public void cancel() {
        canceled = true;
    }

    public boolean isCanceled() {
        return canceled || outer != null && outer.isCanceled();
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
        if (isCanceled()) {
            throw new QueryException(QueryException.Kind.CANCELED, "query was canceled in " + where);
        }
        if (isExpired()) {
            throw new QueryException(QueryException.Kind.TIMEOUT, "query timed out in " + where);
        }
    }
}
