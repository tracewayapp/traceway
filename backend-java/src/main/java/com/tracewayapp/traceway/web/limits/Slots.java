package com.tracewayapp.traceway.web.limits;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * A fixed number of slots with a bounded queue, in which a waiter keeps its place while it looks whether it is still wanted.
 * Whoever takes several gets them at once, and nobody who came later gets one before.
 */
final class Slots {
    enum Outcome { TAKEN, BUSY, GIVEN_UP }

    private static final long LOOK_NANOS = Duration.ofMillis(200).toNanos();

    private static final class Waiter {
        private final Thread thread = Thread.currentThread();
        private final int slots;
        private volatile boolean served;

        Waiter(int slots) {
            this.slots = slots;
        }
    }

    private final int capacity;
    private final int maxWaiters;
    private final Deque<Waiter> waiters = new ArrayDeque<>();
    private int used;

    Slots(int capacity, int maxWaiters) {
        this.capacity = capacity;
        this.maxWaiters = maxWaiters;
    }

    synchronized int used() {
        return used;
    }

    /**
     * Takes slots, waiting for them at most this long.
     *
     * @param slots   at most the capacity
     * @param givenUp asked now and then while waiting; true ends the wait
     */
    Outcome take(int slots, Duration wait, BooleanSupplier givenUp) {
        long deadline = System.nanoTime() + wait.toNanos();
        Waiter waiter = new Waiter(slots);
        synchronized (this) {
            if (waiters.isEmpty() && used + slots <= capacity) {
                used += slots;
                return Outcome.TAKEN;
            }
            if (waiters.size() >= maxWaiters) {
                return Outcome.BUSY;
            }
            waiters.add(waiter);
        }
        while (true) {
            long left = deadline - System.nanoTime();
            if (left > 0) {
                LockSupport.parkNanos(this, Math.min(left, LOOK_NANOS));
            }
            if (waiter.served) {
                return Outcome.TAKEN;
            }
            Outcome end = left <= 0 ? Outcome.BUSY : givenUp.getAsBoolean() ? Outcome.GIVEN_UP : null;
            if (end != null) {
                return leave(waiter) ? end : Outcome.TAKEN;
            }
        }
    }

    /** False when the slots were handed over in the meantime. */
    private synchronized boolean leave(Waiter waiter) {
        boolean left = waiters.remove(waiter);
        serve();
        return left;
    }

    synchronized void release(int slots) {
        used -= slots;
        serve();
    }

    /** Hands the free slots to those who have waited longest. */
    private void serve() {
        for (Waiter next = waiters.peek(); next != null && used + next.slots <= capacity; next = waiters.peek()) {
            waiters.remove();
            used += next.slots;
            next.served = true;
            LockSupport.unpark(next.thread);
        }
    }
}
