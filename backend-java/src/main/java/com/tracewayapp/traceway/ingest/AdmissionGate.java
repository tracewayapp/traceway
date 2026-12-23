package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Caps how many requests of a kind are processed at once, so a burst of fat batches cannot hold decoded copies of all of
 * them in memory. A request that gets no slot in time is answered 503 with {@code Retry-After}, which SDKs and OTLP
 * collectors retry.
 */
public final class AdmissionGate implements Handler {
    private static final int WAITERS_PER_SLOT = 16;
    private static final int MIN_WAITERS = 64;

    /** What a rejected request is told, and what else happens when one is. */
    public record Rejection(String message, String retryAfterSeconds, Runnable listener) {
        public Rejection(String message, String retryAfterSeconds) {
            this(message, retryAfterSeconds, () -> { });
        }
    }

    private final Semaphore slots;
    private final Semaphore waiters;
    private final Duration wait;
    private final Rejection rejection;

    /** @param maxWaiters how many requests may wait for a slot; one more is rejected at once */
    public AdmissionGate(int capacity, int maxWaiters, Duration wait, Rejection rejection) {
        this.slots = new Semaphore(capacity, true);
        this.waiters = new Semaphore(maxWaiters);
        this.wait = wait;
        this.rejection = rejection;
    }

    /**
     * The usual room for waiters. One holds a connection and no body, so it follows how many requests the slots serve in the
     * wait window, not memory.
     */
    public static int waitersFor(int capacity) {
        return (int) Math.min(Math.max((long) WAITERS_PER_SLOT * capacity, MIN_WAITERS), Integer.MAX_VALUE);
    }

    @Override
    public void handle(Ctx c) throws Exception {
        if (!acquire()) {
            rejection.listener().run();
            c.header("Retry-After", rejection.retryAfterSeconds());
            c.abortWithStatusJson(503, GoJson.error(rejection.message()));
            return;
        }
        try {
            // Time spent parked here is not held against the client's upload rate.
            c.requestBody().restart();
            c.next();
        } finally {
            slots.release();
        }
    }

    private boolean acquire() throws InterruptedException {
        if (slots.tryAcquire()) {
            return true;
        }
        if (!waiters.tryAcquire()) {
            return false;
        }
        try {
            return slots.tryAcquire(wait.toNanos(), TimeUnit.NANOSECONDS);
        } finally {
            waiters.release();
        }
    }
}
