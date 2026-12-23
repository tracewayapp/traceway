package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.util.function.ToIntFunction;

/**
 * {@code retention.startDBPruneWorker}: deletes expired main-database rows in one transaction at startup and then once
 * per interval. A failed pass is reported and the next one tries again.
 */
final class PruneWorker implements AutoCloseable {
    static final Duration INTERVAL = Duration.ofHours(24);

    private final String name;
    private final ToIntFunction<Handle> prune;
    private final Thread thread;

    private PruneWorker(String name, ToIntFunction<Handle> prune) {
        this.name = name;
        this.prune = prune;
        this.thread = Thread.ofVirtual().name("prune-" + name).unstarted(this::run);
    }

    static PruneWorker start(String name, ToIntFunction<Handle> prune) {
        Log.logf("Starting %s prune worker (interval: 24h0m0s)", name);
        PruneWorker worker = new PruneWorker(name, prune);
        worker.thread.start();
        return worker;
    }

    private void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                pruneOnce();
                Thread.sleep(INTERVAL);
            }
        } catch (InterruptedException e) {
            // Stopped.
        }
    }

    private void pruneOnce() {
        try {
            Db.transaction(prune::applyAsInt);
        } catch (RuntimeException e) {
            Log.error("retention: prune " + name + " failed", e);
        }
    }

    @Override
    public void close() {
        thread.interrupt();
    }
}
