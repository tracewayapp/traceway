package com.tracewayapp.traceway.queries.sql;

import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSql;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import com.tracewayapp.traceway.telemetry.read.ReadDeadline;
import com.tracewayapp.traceway.telemetry.read.Sql;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Runs the reads of a query on ClickHouse and stops them when the query is interrupted. */
public final class ClickHouseRead {
    /** Handles one row; returns false to stop reading. */
    @FunctionalInterface
    public interface RowReader {
        boolean read(ResultRows row) throws IOException;
    }

    private static final String WHERE = "storage read";
    private static final long POLL_MILLIS = 100;
    private static final int ROWS_BETWEEN_CHECKS = 1024;
    private static final ScheduledExecutorService WATCH = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("clickhouse-interrupts").factory());

    private ClickHouseRead() {}

    /** Reads the rows one by one, throwing {@link StoreException} when the database fails. */
    public static void run(SqlRead read, Interruption interruption, RowReader reader) {
        within(interruption, () -> ClickHouseSql.read(Sql.of(read.text(), read.arguments().toArray()), rows -> {
            int count = 0;
            while (rows.next()) {
                if (++count % ROWS_BETWEEN_CHECKS == 0) {
                    interruption.check(WHERE);
                }
                if (!reader.read(rows)) {
                    break;
                }
            }
            return null;
        }));
    }

    /** Runs reads that go through {@link ClickHouseSql}. */
    public static <T> T within(Interruption interruption, Supplier<T> reads) {
        interruption.check(WHERE);
        try (Watch watch = new Watch(interruption)) {
            return ReadDeadline.within(Duration.ofNanos(Math.max(interruption.remaining(), 1)), reads::get);
        } catch (DeadlineExceededException e) {
            interruption.check(WHERE);
            throw new StoreException(e);
        } catch (TelemetryReadException e) {
            interruption.check(WHERE);
            throw new StoreException(e.getCause());
        }
    }

    /** Interrupts the reading thread once the query is canceled, which closes its connection and so ends the statement. */
    private static final class Watch implements AutoCloseable {
        private final Thread reading = Thread.currentThread();
        private final ScheduledFuture<?> poll;
        private boolean closed;
        private boolean interrupted;

        Watch(Interruption interruption) {
            poll = WATCH.scheduleAtFixedRate(() -> stop(interruption), POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
        }

        private synchronized void stop(Interruption interruption) {
            if (!closed && !interrupted && interruption.isCanceled()) {
                interrupted = true;
                reading.interrupt();
            }
        }

        /** The thread goes on to answer the request, so an interrupt of ours must not outlive the read. */
        @Override
        public synchronized void close() {
            closed = true;
            poll.cancel(false);
            if (interrupted) {
                Thread.interrupted();
            }
        }
    }
}
