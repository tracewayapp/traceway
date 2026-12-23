package com.tracewayapp.traceway.net;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Go's {@code context.WithTimeout} for one outbound operation. When the time is up, or {@link #cancel} is called,
 * every socket the operation registered is closed, which ends whatever read, write or connect it was blocked in;
 * {@link #failure} then names the reason in Go's words.
 */
public final class CallContext implements AutoCloseable {
    public static final String DEADLINE_EXCEEDED = "context deadline exceeded";
    public static final String CANCELED = "context canceled";

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("call-deadlines").factory());

    private final long deadline;
    private final ScheduledFuture<?> timer;
    private final Set<Closeable> resources = new HashSet<>();
    private final CountDownLatch ended = new CountDownLatch(1);
    private volatile String failure;

    private CallContext(Duration timeout) {
        this.deadline = System.nanoTime() + timeout.toNanos();
        this.timer = TIMER.schedule(() -> end(DEADLINE_EXCEEDED), timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    public static CallContext withTimeout(Duration timeout) {
        return new CallContext(timeout);
    }

    /** Null while the operation may go on, else {@link #DEADLINE_EXCEEDED} or {@link #CANCELED}. */
    public String failure() {
        return failure;
    }

    public Duration remaining() {
        return Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
    }

    public void cancel() {
        end(CANCELED);
    }

    private void end(String reason) {
        Set<Closeable> open;
        synchronized (this) {
            if (failure != null) {
                return;
            }
            failure = reason;
            open = Set.copyOf(resources);
            resources.clear();
        }
        ended.countDown();
        // SSLSocket.close may block on its peer; the timer thread must not.
        open.forEach(r -> Thread.startVirtualThread(() -> closeQuietly(r)));
    }

    /** Closes {@code resource} when the context ends; closes it at once when it already has. */
    public <T extends Closeable> T closeOnEnd(T resource) {
        synchronized (this) {
            if (failure == null) {
                resources.add(resource);
                return resource;
            }
        }
        closeQuietly(resource);
        return resource;
    }

    public synchronized void release(Closeable resource) {
        resources.remove(resource);
    }

    /** Waits until the context ends or {@code time} has passed; true when it ended. */
    boolean awaitEnd(Duration time) throws InterruptedException {
        return ended.await(time.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** Ends the timer. Registered resources belong to the caller and stay open. */
    @Override
    public void close() {
        timer.cancel(false);
    }

    static void closeQuietly(Closeable resource) {
        try {
            resource.close();
        } catch (IOException e) {
            // The operation this resource belonged to is over.
        }
    }
}
