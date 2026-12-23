package com.tracewayapp.traceway.ops;

import com.tracewayapp.traceway.config.Log;

import java.time.Duration;

/** Background work that runs at once and then every interval, one run at a time, until it is stopped. */
public final class Periodic implements AutoCloseable {
    private static final Duration STOP_WAIT = Duration.ofSeconds(5);

    private final Thread thread;

    private Periodic(String name, Duration first, Duration interval, Runnable work) {
        thread = Thread.ofPlatform().daemon().name(name).unstarted(() -> run(name, first, interval, work));
    }

    public static Periodic start(String name, Duration interval, Runnable work) {
        return startAfter(name, Duration.ZERO, interval, work);
    }

    /** Waits {@code first} before the first run. */
    public static Periodic startAfter(String name, Duration first, Duration interval, Runnable work) {
        Periodic periodic = new Periodic(name, first, interval, work);
        periodic.thread.start();
        return periodic;
    }

    private static void run(String name, Duration first, Duration interval, Runnable work) {
        long next = System.nanoTime() + first.toNanos();
        try {
            while (true) {
                Thread.sleep(Duration.ofNanos(Math.max(0, next - System.nanoTime())));
                // A run longer than the interval is followed by the next one at once, not by every one it missed.
                next = Math.max(next + interval.toNanos(), System.nanoTime());
                try {
                    work.run();
                } catch (RuntimeException | Error e) {
                    Log.error(name + " failed", e);
                }
            }
        } catch (InterruptedException e) {
            // Stopped.
        }
    }

    /** Interrupts a run in progress and gives it a moment to end. */
    @Override
    public void close() {
        thread.interrupt();
        try {
            thread.join(STOP_WAIT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
