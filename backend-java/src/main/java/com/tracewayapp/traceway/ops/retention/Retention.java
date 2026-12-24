package com.tracewayapp.traceway.ops.retention;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.ops.Periodic;
import com.tracewayapp.traceway.ops.moveover.MoveOverWorker;
import com.tracewayapp.traceway.ops.rollup.RollupRepairWorker;
import com.tracewayapp.traceway.outbox.OutboxRepository;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Every worker that keeps the databases and the local object store from growing without end. The expired sign-in rows are
 * pruned by the agentauth module; ClickHouse expires its own tables.
 */
@Singleton
public final class Retention implements AutoCloseable {
    private static final Duration HOURLY = Duration.ofHours(1);
    private static final Duration LOG_CAP_INTERVAL = Duration.ofMinutes(1);

    private final Config config;
    private final Db db;
    private final OutboxRepository outboxRepository;
    private final MoveOverWorker moveOverWorker;
    private final RollupRepairWorker rollupRepairWorker;
    private final TelemetryRetention telemetryRetention;
    private final List<AutoCloseable> workers = new ArrayList<>();

    @Inject
    Retention(Config config, Db db, OutboxRepository outboxRepository, MoveOverWorker moveOverWorker,
            RollupRepairWorker rollupRepairWorker, TelemetryRetention telemetryRetention) {
        this.config = config;
        this.db = db;
        this.outboxRepository = outboxRepository;
        this.moveOverWorker = moveOverWorker;
        this.rollupRepairWorker = rollupRepairWorker;
        this.telemetryRetention = telemetryRetention;
    }

    public void start() {
        Config cfg = config;
        int telemetryDays = 0;
        if (db.telemetry() != null) {
            Window window = Window.telemetry(db.duckDb() != null, cfg.sqliteRetentionDays, cfg.duckDBRetentionDays);
            telemetryDays = window.days();
            telemetry(window);
            logCap(maxRows(cfg.logRecordsMaxRows));
        }
        Window recordings = Window.of(cfg.sessionRecordingRetentionDays, "SESSION_RECORDING_RETENTION_DAYS");
        if (recordings.forever()) {
            Log.logf("Session recording disk cleanup disabled (SESSION_RECORDING_RETENTION_DAYS=0)");
        } else {
            files(cfg, "session recording disk cleanup", "recordings", "recordings", recordings);
        }
        Window profiles = Window.of(cfg.profileRetentionDays, "PROFILE_RETENTION_DAYS");
        if (profiles.forever()) {
            Log.logf("Profile raw archive disk cleanup disabled (PROFILE_RETENTION_DAYS=0)");
        } else if (GoStrings.parseBool(cfg.profileArchiveRaw.trim())) {
            files(cfg, "profile raw archive disk cleanup", "profile_archives", "profiles", profiles);
        }
        Window screenshots = Window.of(cfg.syntheticsScreenshotRetentionDays, "SYNTHETICS_SCREENSHOT_RETENTION_DAYS");
        if (!screenshots.forever()) {
            files(cfg, "synthetics screenshot disk cleanup", "synthetics_artifacts", "synthetics", screenshots);
        }
        workers.add(PruneWorker.start(db, "notification_outbox", tx -> outboxRepository.pruneTerminal(tx,
                Instant.now().minus(Duration.ofDays(7)), Instant.now().minus(Duration.ofDays(30)))));
        Periodic moveOver = moveOverWorker.start(cfg, telemetryDays);
        if (moveOver != null) {
            workers.add(moveOver);
        }
        Periodic rollupRepair = rollupRepairWorker.start(cfg);
        if (rollupRepair != null) {
            workers.add(rollupRepair);
        }
    }

    private void telemetry(Window window) {
        if (window.forever()) {
            Log.logf("Telemetry retention disabled (%s=0)", window.variable());
            // Folding histogram rows is not retention: without it every read of a long range merges minute rows for good.
            workers.add(Periodic.start("telemetry upkeep", HOURLY, worker -> Monitoring.runTask("retention.histograms", () -> {
                telemetryRetention.compactHistograms();
                telemetryRetention.reclaimDisk(worker::stopping);
            })));
            return;
        }
        Log.logf("Starting telemetry retention worker (TTL: %d days, interval: 1h0m0s, via %s)", window.days(), window.variable());
        workers.add(Periodic.start("telemetry retention", HOURLY, worker -> Monitoring.runTask("retention.telemetry",
                () -> telemetryRetention.prune(window.days(), worker::stopping))));
    }

    private void logCap(int maxRows) {
        if (maxRows == 0) {
            return;
        }
        Log.logf("Starting log_records row cap worker (max rows: %d, interval: 1m0s)", maxRows);
        workers.add(Periodic.start("log row cap", LOG_CAP_INTERVAL, () -> Monitoring.runTask("retention.log_cap", () -> {
            try {
                if (telemetryRetention.capLogRecords(maxRows) == 0) {
                    Monitoring.skipTask();
                }
            } catch (RuntimeException e) {
                Log.errorOnSpan("retention: log_records row cap delete failed", e);
            }
        })));
    }

    /** 0, which is no cap, for anything but a positive number. */
    static int maxRows(String value) {
        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void files(Config cfg, String what, String task, String subdirectory, Window window) {
        if (!cfg.storageType.isEmpty() && !cfg.storageType.equals("local")) {
            return;
        }
        Path directory = Path.of(cfg.storagePath.isEmpty() ? "./storage" : cfg.storagePath).toAbsolutePath().normalize()
                .resolve(subdirectory);
        if (!FileCleanup.isDedicated(directory)) {
            Log.error("retention: refusing to clean shallow " + subdirectory + " dir \"" + directory
                    + "\": set STORAGE_PATH to a dedicated directory", null);
            return;
        }
        Log.logf("Starting %s worker (TTL: %d days, dir: %s)", what, window.days(), directory);
        workers.add(Periodic.start(what, HOURLY, new FileCleanup(task, directory, window.days())::run));
    }

    @Override
    public void close() {
        for (AutoCloseable worker : workers) {
            try {
                worker.close();
            } catch (Exception e) {
                Log.error("stopping retention", e);
            }
        }
    }
}
