package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;

import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Turns new uploads away once the server is stopping, and lets the stop wait for the ones already admitted, so their report
 * hooks have run. The exports of the server's own monitoring still pass: they carry what the shutdown itself reports.
 */
public final class IngestDrain {
    private static final ReentrantReadWriteLock ACTIVE = new ReentrantReadWriteLock();
    private static volatile boolean stopping;
    private static volatile String selfAuthorization = "";

    private IngestDrain() {}

    /** The project token the server reports itself with ({@code middleware.InitIngestDrain}). */
    public static void exempt(String selfMonitoringToken) {
        selfAuthorization = selfMonitoringToken.isEmpty() ? "" : "Bearer " + selfMonitoringToken;
    }

    /** Refuses new uploads and returns when the admitted ones are done. */
    public static void stop() {
        ACTIVE.writeLock().lock();
        try {
            stopping = true;
        } finally {
            ACTIVE.writeLock().unlock();
        }
    }

    static void run(Ctx c, Handler gate) throws Exception {
        if (!selfAuthorization.isEmpty() && c.fullPath().startsWith("/api/otel/v1/")
                && c.header("Authorization").equals(selfAuthorization)) {
            gate.handle(c);
            return;
        }
        // The plain tryLock fails while a stop is waiting for the write lock.
        if (!ACTIVE.hasQueuedThreads() && ACTIVE.readLock().tryLock()) {
            try {
                if (!stopping) {
                    gate.handle(c);
                    return;
                }
            } finally {
                ACTIVE.readLock().unlock();
            }
        }
        c.header("Retry-After", "2");
        c.abortWithStatusJson(503, GoJson.error("server shutting down, retry later"));
    }
}
