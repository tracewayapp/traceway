package com.tracewayapp.traceway.services.ingest;

import java.time.Duration;

/** Hears of every stored upload, on the request that brought it: longer work belongs on another thread. */
@FunctionalInterface
public interface ReportListener {
    void stored(ReportEvent event);

    /**
     * The server is shutting down and no upload can be reported any more, so counts can be saved. Recordings are still being
     * stored meanwhile: slow storage must not take that time away.
     */
    default void lastStored(Duration timeLeft) {}
}
