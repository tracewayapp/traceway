package com.tracewayapp.traceway.services.sdkconfig;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.sdkconfig.CaptureStage;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.transactional.SdkConfigRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Records when a capture reached a client, was applied there and sent its first data. Each stage happens once, so it is
 * written once per process and never on the request: a poll or an upload only notes it, and one thread writes what was
 * noted. A write on the request would hold its admission slot while it waits for the single SQLite connection.
 */
@Service
public class CaptureProgressRecorder {
    record Key(UUID projectId, UUID captureId, CaptureStage stage) {}

    interface Writer {
        void write(Map<Key, Instant> batch) throws Exception;
    }

    /** What may wait for the writer; a stage noted while it is full is noted again by a later poll or upload. */
    static final int MAX_PENDING = 1024;
    /** Bounds memory when clients send ids of captures that do not exist; starting over costs one more update per stage. */
    static final int MAX_RECORDED = 16_384;
    /** Outlives the longest capture, 24 hours. */
    private static final Duration RECORDED_TTL = Duration.ofHours(25);
    private static final Duration PRUNE_INTERVAL = Duration.ofHours(1);
    private static final Duration ERROR_REPORT_INTERVAL = Duration.ofMinutes(1);


    private final Writer writer;
    private final Clock clock;
    private final Map<Key, Instant> pending = new HashMap<>();
    private final Map<Key, Instant> recorded = new HashMap<>();
    private final Semaphore wake = new Semaphore(0);
    private Instant lastPrune = Instant.EPOCH;
    private Instant lastError = Instant.EPOCH;

    @Autowired
    CaptureProgressRecorder(Db db, SdkConfigRepository repository) {
        this(batch -> store(db, repository, batch), Clock.systemUTC());
    }

    CaptureProgressRecorder(Writer writer, Clock clock) {
        this.writer = writer;
        this.clock = clock;
    }

    /** Notes that a client reached a stage, stamped with now, and returns at once. A stage already written is ignored. */
    public void mark(UUID projectId, UUID captureId, CaptureStage stage) {
        Key key = new Key(projectId, captureId, stage);
        synchronized (this) {
            if (recorded.containsKey(key) || pending.containsKey(key) || pending.size() >= MAX_PENDING) {
                return;
            }
            pending.put(key, clock.instant());
        }
        wake.release();
    }

    public Thread start() {
        return Thread.ofVirtual().name("capture-progress").start(() -> {
            try {
                while (true) {
                    wake.acquire();
                    wake.drainPermits();
                    Monitoring.runTask("captureprogress.record", this::drain);
                }
            } catch (InterruptedException e) {
                // Stopped with the module.
            }
        });
    }

    /**
     * Writes everything pending in one transaction. Entries stay pending meanwhile, so a stage noted again is not queued
     * twice; a failed batch is dropped and comes back with the next report.
     */
    void drain() {
        Map<Key, Instant> batch;
        synchronized (this) {
            batch = Map.copyOf(pending);
        }
        if (batch.isEmpty()) {
            Monitoring.skipTask();
            return;
        }
        Exception failure = null;
        try {
            writer.write(batch);
        } catch (Exception e) {
            failure = e;
        }
        if (settle(batch, failure == null)) {
            Log.errorOnSpan("recording progress of " + batch.size() + " capture stages", failure);
        }
    }

    /** Returns whether a failure is to be reported. */
    private synchronized boolean settle(Map<Key, Instant> batch, boolean written) {
        Instant now = clock.instant();
        for (Key key : batch.keySet()) {
            pending.remove(key);
            if (written) {
                recorded.put(key, now);
            }
        }
        if (!now.isBefore(lastPrune.plus(PRUNE_INTERVAL))) {
            recorded.values().removeIf(at -> now.isAfter(at.plus(RECORDED_TTL)));
            lastPrune = now;
        }
        if (recorded.size() > MAX_RECORDED) {
            recorded.clear();
        }
        if (written || now.isBefore(lastError.plus(ERROR_REPORT_INTERVAL))) {
            return false;
        }
        lastError = now;
        return true;
    }

    private static void store(Db db, SdkConfigRepository repository, Map<Key, Instant> batch) {
        db.transaction(() -> {
            batch.forEach((key, at) -> repository.markCaptureProgress(key.projectId, key.captureId, key.stage, at));
            return null;
        });
    }
}
