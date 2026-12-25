package com.tracewayapp.traceway.services.ops;

import com.tracewayapp.traceway.config.Log;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Background work that runs at once and then again and again, one run at a time, until it is closed. Closing never cuts a run
 * short; one that may take long asks {@link #stopping} in between.
 */
public final class Periodic implements AutoCloseable {
    private final CountDownLatch closed = new CountDownLatch(1);

    private Periodic() {}

    public static Periodic start(String name, Duration interval, Runnable work) {
        return start(name, interval, _ -> work.run());
    }

    /** Starts a run every interval, or right after a run that took longer. The work is told which worker runs it. */
    public static Periodic start(String name, Duration interval, Consumer<Periodic> work) {
        return start(name, interval, false, work);
    }

    /** Pauses between the end of a run and the start of the next one. */
    public static Periodic startSpaced(String name, Duration pause, Consumer<Periodic> work) {
        return start(name, pause, true, work);
    }

    private static Periodic start(String name, Duration interval, boolean spaced, Consumer<Periodic> work) {
        Periodic periodic = new Periodic();
        Thread.ofPlatform().daemon().name(name).start(() -> periodic.run(name, interval, spaced, work));
        return periodic;
    }

    private void run(String name, Duration interval, boolean spaced, Consumer<Periodic> work) {
        long next = System.nanoTime();
        try {
            while (!closed.await(next - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                try {
                    work.accept(this);
                } catch (RuntimeException | Error e) {
                    Log.error(name + " failed", e);
                }
                next = Math.max((spaced ? System.nanoTime() : next) + interval.toNanos(), System.nanoTime());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean stopping() {
        return closed.getCount() == 0;
    }

    @Override
    public void close() {
        closed.countDown();
    }
}
