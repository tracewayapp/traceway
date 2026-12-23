package com.tracewayapp.traceway.ops.lifecycle;

import com.tracewayapp.traceway.config.Log;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Ends the server's work within a time limit. Everything stops at the same time, so a slow part cannot keep another from saving
 * what it holds. The HTTP server is not one of the parts: it answers until the process ends, since a server that monitors itself
 * still has to take its own last export.
 *
 * @param timeLeft what is left of the limit
 * @param drain    saves collected client metrics: at once, and again when all parts stopped, since uploads finish meanwhile
 * @param flush    exports buffered telemetry; it runs halfway through the limit when parts are still busy by then
 * @param close    ends self-monitoring, within the time it is given
 */
record Shutdown(Supplier<Duration> timeLeft, List<Runnable> parts, Runnable drain, Runnable flush, Consumer<Duration> close) {
    void run() {
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        CompletableFuture<?>[] stopping = parts.stream()
                .map(part -> CompletableFuture.runAsync(guarded(part), threads)).toArray(CompletableFuture[]::new);
        CompletableFuture<Void> firstDrain = CompletableFuture.runAsync(guarded(drain), threads);
        CompletableFuture<Void> all = CompletableFuture.allOf(stopping).thenCombine(firstDrain, (_, _) -> null)
                .thenRunAsync(guarded(drain), threads);
        boolean finished = finished(all, timeLeft.get().dividedBy(2));
        if (!finished) {
            CompletableFuture<Void> flushed = CompletableFuture.runAsync(guarded(flush), threads);
            finished = finished(CompletableFuture.allOf(all, flushed), timeLeft.get());
        }
        close.accept(timeLeft.get());
        if (!finished) {
            Log.local("ERROR: shutdown did not finish in time");
        }
    }

    private static Runnable guarded(Runnable work) {
        return () -> {
            try {
                work.run();
            } catch (RuntimeException | Error e) {
                Log.error("shutdown", e);
            }
        };
    }

    private static boolean finished(CompletableFuture<Void> work, Duration limit) {
        try {
            work.get(limit.toNanos(), TimeUnit.NANOSECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }
}
