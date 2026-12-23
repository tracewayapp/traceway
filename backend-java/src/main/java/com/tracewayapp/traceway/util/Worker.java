package com.tracewayapp.traceway.util;

import com.tracewayapp.traceway.config.Log;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** A background loop that runs its task on every poll and whenever {@link #wake} is called; wakeups do not add up. */
public final class Worker {
    private final String name;
    private final Runnable task;
    private final Semaphore signal = new Semaphore(0);
    private volatile Thread thread;

    public Worker(String name, Runnable task) {
        this.name = name;
        this.task = task;
    }

    public synchronized void start(Duration poll) {
        // Assigned before it runs: the loop ends as soon as it is no longer the current thread.
        thread = Thread.ofPlatform().daemon().name(name).unstarted(() -> loop(poll));
        thread.start();
    }

    private void loop(Duration poll) {
        Thread self = Thread.currentThread();
        // A steady tick: a wakeup in between does not move it.
        long next = System.nanoTime() + poll.toNanos();
        while (thread == self) {
            try {
                if (!signal.tryAcquire(Math.max(0, next - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    next = Math.max(next + poll.toNanos(), System.nanoTime());
                }
                signal.drainPermits();
            } catch (InterruptedException e) {
                return;
            }
            if (thread != self) {
                return;
            }
            try {
                task.run();
            } catch (RuntimeException | Error e) {
                Log.error(name + " failed", e);
            }
        }
    }

    public void wake() {
        if (signal.availablePermits() == 0) {
            signal.release();
        }
    }

    /** Ends the loop after the run in progress, which gets up to five seconds. */
    public synchronized void stop() {
        Thread t = thread;
        thread = null;
        if (t == null) {
            return;
        }
        signal.release();
        try {
            t.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
