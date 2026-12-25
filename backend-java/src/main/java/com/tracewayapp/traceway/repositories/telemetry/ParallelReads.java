package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Runs the reads of one answer at the same time, under the {@link ReadDeadline} of the block. When one fails the others are
 * interrupted, and every result throws that failure.
 */
public final class ParallelReads implements AutoCloseable {
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Interruption reads = ReadDeadline.interruption();
    private final AtomicReference<RuntimeException> failure = new AtomicReference<>();

    /** @return waits for the read and gives its result */
    public <T> Supplier<T> start(Supplier<T> read) {
        Future<T> result = threads.submit(Monitoring.inherit(() -> {
            try {
                return ReadDeadline.within(reads, read::get);
            } catch (RuntimeException e) {
                failure.compareAndSet(null, e);
                reads.cancel();
                throw e;
            }
        }));
        return () -> {
            try {
                return result.get();
            } catch (ExecutionException e) {
                throw failure.get() != null ? failure.get() : new IllegalStateException(e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ReadCanceledException(e);
            }
        };
    }

    /** Interrupts what is still running and waits for it to end. */
    @Override
    public void close() {
        reads.cancel();
        threads.close();
    }
}
