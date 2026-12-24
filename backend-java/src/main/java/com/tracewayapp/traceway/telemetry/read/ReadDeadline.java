package com.tracewayapp.traceway.telemetry.read;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * How long the telemetry reads of a block may take, all of them together. A statement still running at the end is
 * interrupted in the database, so a slow scan gives its connection back. A deadline inside another one can only
 * shorten it.
 */
public final class ReadDeadline {
    private static final ScopedValue<Long> END = ScopedValue.newInstance();
    private static final ScheduledThreadPoolExecutor TIMER = timer();

    private ReadDeadline() {}

    private static ScheduledThreadPoolExecutor timer() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("read-deadline").factory());
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    /** Runs a block of reads; one that is cut short throws {@link DeadlineExceededException}. */
    public static <T, X extends Throwable> T within(Duration limit, ScopedValue.CallableOp<T, X> reads) throws X {
        long end = System.nanoTime() + limit.toNanos();
        if (END.isBound() && END.get() - end < 0) {
            end = END.get();
        }
        return ScopedValue.where(END, end).call(reads);
    }

    /** Whether the deadline of this block has passed. */
    static boolean passed() {
        return END.isBound() && END.get() - System.nanoTime() <= 0;
    }

    /** What is left of the deadline, null without one. */
    static Duration left() {
        return END.isBound() ? Duration.ofNanos(Math.max(END.get() - System.nanoTime(), 1)) : null;
    }

    static void check() {
        if (passed()) {
            throw new DeadlineExceededException(null);
        }
    }

    /** Interrupts the statement at the deadline, until closed. */
    static Watch watch(Statement statement) {
        return new Watch(statement);
    }

    static final class Watch implements AutoCloseable {
        private final Statement statement;
        private final ScheduledFuture<?> timeout;
        private boolean closed;

        private Watch(Statement statement) {
            this.statement = statement;
            this.timeout = END.isBound()
                    ? TIMER.schedule(this::interrupt, END.get() - System.nanoTime(), TimeUnit.NANOSECONDS) : null;
        }

        /** Never after {@link #close}: the connection may be running another request's statement by then. */
        private synchronized void interrupt() {
            if (closed) {
                return;
            }
            try {
                statement.cancel();
            } catch (SQLException e) {
                // The statement ended on its own; the read reports what it got.
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (timeout != null) {
                timeout.cancel(false);
            }
        }
    }
}
