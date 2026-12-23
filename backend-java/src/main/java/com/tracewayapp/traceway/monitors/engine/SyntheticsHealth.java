package com.tracewayapp.traceway.monitors.engine;

import com.tracewayapp.traceway.db.Repositories;

/** The {@code synthetics} part of {@code GET /api/health/deep}. */
@FunctionalInterface
public interface SyntheticsHealth {
    static SyntheticsHealth get() {
        return Repositories.get(SyntheticsHealth.class);
    }

    /**
     * @param oldestQueuedAgeSec since the longest waiting run was due: near zero in a healthy queue, even under load
     * @param runnersOnline      runners that polled within the last two minutes
     */
    record Stats(String browserMode, int queuedRuns, int claimedRuns, long oldestQueuedAgeSec, int checksDown,
                 int runnersOnline, long executedTotal, long missedTotal) {}

    /** Reads the main database in a transaction of its own. */
    Stats snapshot();
}
