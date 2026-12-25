package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.error.ApiException;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

/**
 * Turns new uploads away once the server is stopping, and lets the stop wait for the ones already admitted, so their report
 * hooks have run. The exports of the server's own monitoring still pass: they carry what the shutdown itself reports.
 */
@Service
public class IngestDrain {
    private final ReentrantReadWriteLock active = new ReentrantReadWriteLock();
    private volatile boolean stopping;
    private volatile String selfAuthorization = "";

    /** @param selfMonitoringToken the project token the server reports itself with, or "" */
    public void exempt(String selfMonitoringToken) {
        selfAuthorization = selfMonitoringToken.isEmpty() ? "" : "Bearer " + selfMonitoringToken;
    }

    /** Refuses new uploads and returns when the admitted ones are done. */
    public void stop() {
        active.writeLock().lock();
        try {
            stopping = true;
        } finally {
            active.writeLock().unlock();
        }
    }

    /**
     * Lets an upload in, or refuses it with 503 once the server is stopping.
     *
     * @return whether the upload has to {@link #leave}: the server's own reports are let through without being counted
     */
    public boolean enter(String route, String authorization) {
        if (!selfAuthorization.isEmpty() && route.startsWith("/api/otel/v1/") && authorization.equals(selfAuthorization)) {
            return false;
        }
        // The plain tryLock fails while a stop is waiting for the write lock.
        if (!active.hasQueuedThreads() && active.readLock().tryLock()) {
            if (!stopping) {
                return true;
            }
            active.readLock().unlock();
        }
        throw new ApiException(503, "server shutting down, retry later").with(HttpHeaders.RETRY_AFTER, "2");
    }

    public void leave() {
        active.readLock().unlock();
    }
}
