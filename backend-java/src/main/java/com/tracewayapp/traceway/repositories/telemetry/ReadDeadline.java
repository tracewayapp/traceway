package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.query.promql.engine.Interruption;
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
    private static final ScopedValue<Interruption> QUERY = ScopedValue.newInstance();
    /** How often a running statement looks whether its query was canceled. */
    private static final long POLL_MILLIS = 100;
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

    /** As {@link #within(Duration, ScopedValue.CallableOp)}, and reads also end with {@link ReadCanceledException} once the query is canceled. */
    public static <T, X extends Throwable> T within(Interruption query, ScopedValue.CallableOp<T, X> reads) throws X {
        return ScopedValue.where(QUERY, query)
                .call(() -> within(Duration.ofNanos(Math.max(query.remaining(), 1)), reads));
    }

    /** For a query engine that runs within this block: ends after {@code limit}, or with the query of the block. */
    public static Interruption interruption(Duration limit) {
        return QUERY.isBound() ? QUERY.get().within(limit) : Interruption.after(limit);
    }

    /** For reads of this block that run on threads of their own: ends with the deadline or the query of the block. */
    static Interruption interruption() {
        Duration left = left();
        return interruption(left == null ? Duration.ofDays(1) : left);
    }

    /** What is left of the deadline, null without one. */
    public static Duration left() {
        return END.isBound() ? Duration.ofNanos(Math.max(END.get() - System.nanoTime(), 1)) : null;
    }

    public static void check() {
        if (canceled() || passed()) {
            throw failure(null);
        }
    }

    /** What a read that failed with {@code e} throws. */
    public static RuntimeException failure(Exception e) {
        return canceled() ? new ReadCanceledException(e) : passed() ? new DeadlineExceededException(e) : new TelemetryReadException(e);
    }

    private static boolean passed() {
        return END.isBound() && END.get() - System.nanoTime() <= 0;
    }

    private static boolean canceled() {
        return QUERY.isBound() && QUERY.get().isCanceled();
    }

    /** Interrupts the statement at the deadline or when its query is canceled, until closed. */
    public static Watch watch(Statement statement) {
        Watch watch = new Watch(() -> {
            try {
                statement.cancel();
            } catch (SQLException e) {
                // The statement ended on its own; the read reports what it got.
            }
        });
        if (END.isBound()) {
            watch.timeout = TIMER.schedule(watch::stop, END.get() - System.nanoTime(), TimeUnit.NANOSECONDS);
        }
        return watch;
    }

    /**
     * Interrupts this thread when its query is canceled, until closed. ClickHouse then sees the connection close and ends the
     * statement; it knows the deadline itself.
     */
    public static Watch watchThread() {
        return new Watch(Thread.currentThread()::interrupt) {
            /** The thread goes on to answer the request, so an interrupt of ours must not outlive the read. */
            @Override
            public synchronized void close() {
                super.close();
                if (stopped) {
                    Thread.interrupted();
                }
            }
        };
    }

    public static class Watch implements AutoCloseable {
        private final Runnable stop;
        private final ScheduledFuture<?> poll;
        private ScheduledFuture<?> timeout;
        private boolean closed;
        boolean stopped;

        private Watch(Runnable stop) {
            this.stop = stop;
            this.poll = QUERY.isBound() ? poll(QUERY.get()) : null;
        }

        private ScheduledFuture<?> poll(Interruption query) {
            return TIMER.scheduleAtFixedRate(() -> {
                if (query.isCanceled()) {
                    stop();
                }
            }, POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
        }

        /** Never after {@link #close}: the connection may be running another request's statement by then. */
        private synchronized void stop() {
            if (!closed) {
                stopped = true;
                stop.run();
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (timeout != null) {
                timeout.cancel(false);
            }
            if (poll != null) {
                poll.cancel(false);
            }
        }
    }
}
