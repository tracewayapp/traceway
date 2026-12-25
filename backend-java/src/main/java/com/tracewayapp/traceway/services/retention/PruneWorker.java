package com.tracewayapp.traceway.services.retention;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.services.ops.Periodic;
import java.time.Duration;
import java.util.function.IntSupplier;

/**
 * Deletes expired rows of the main database in one transaction, at startup and then once a day. A failed pass is reported and
 * the next one tries again.
 */
public final class PruneWorker implements AutoCloseable {
    private static final Duration INTERVAL = Duration.ofHours(24);

    private final Periodic worker;

    private PruneWorker(Periodic worker) {
        this.worker = worker;
    }

    /** @param prune returns how many rows it deleted */
    public static PruneWorker start(Db db, String name, IntSupplier prune) {
        Log.info("Starting %s prune worker (interval: 24h0m0s)", name);
        return new PruneWorker(Periodic.start("prune " + name, INTERVAL, () -> run(db, name, prune)));
    }

    static void run(Db db, String name, IntSupplier prune) {
        Monitoring.runTask("retention." + name, () -> {
            try {
                if (db.transaction(prune::getAsInt) == 0) {
                    Monitoring.skipTask();
                }
            } catch (RuntimeException e) {
                Log.errorOnSpan("retention: prune " + name + " failed", e);
            }
        });
    }

    @Override
    public void close() {
        worker.close();
    }
}
