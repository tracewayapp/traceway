package com.tracewayapp.traceway.web.limits;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/** A fixed number of slots with a bounded queue, in which a waiter keeps its place while it looks whether it is still wanted. */
final class Slots {
    enum Outcome { TAKEN, BUSY, GIVEN_UP }

    private static final long LOOK_NANOS = Duration.ofMillis(200).toNanos();

    private static final class Waiter {
        private final Thread thread = Thread.currentThread();
        private volatile boolean served;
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
     * Takes a slot, waiting for one at most this long.
     *
     * @param givenUp asked now and then while waiting; true ends the wait
     */
    Outcome take(Duration wait, BooleanSupplier givenUp) {
        long deadline = System.nanoTime() + wait.toNanos();
        Waiter waiter = new Waiter();
        synchronized (this) {
            if (used < capacity) {
                used++;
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

    /** False when a slot was handed over in the meantime. */
    private synchronized boolean leave(Waiter waiter) {
        return waiters.remove(waiter);
    }

    /** Hands the slot to the one who has waited longest. */
    synchronized void release() {
        Waiter next = waiters.poll();
        if (next == null) {
            used--;
            return;
        }
        next.served = true;
        LockSupport.unpark(next.thread);
    }
}
