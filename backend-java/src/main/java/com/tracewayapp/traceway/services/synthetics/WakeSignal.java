package com.tracewayapp.traceway.services.synthetics;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Wakes one waiting loop; signals nobody waited for count as one. */
public final class WakeSignal {
    private final Semaphore pending = new Semaphore(0);

    public synchronized void signal() {
        if (pending.availablePermits() == 0) {
            pending.release();
        }
    }

    /** Returns when signalled or after {@code limit}. */
    public void await(Duration limit) throws InterruptedException {
        pending.tryAcquire(limit.toNanos(), TimeUnit.NANOSECONDS);
    }
}
