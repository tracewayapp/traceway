package com.tracewayapp.traceway.services.retention;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.RetentionSettings;
import com.tracewayapp.traceway.config.RetentionSettings.Window;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.transactional.OutboxRepository;
import com.tracewayapp.traceway.services.moveover.MoveOverWorker;
import com.tracewayapp.traceway.services.ops.Periodic;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Every worker that keeps the databases and the local object store from growing without end. The expired sign-in rows are
 * pruned by the agentauth module; ClickHouse expires its own tables.
 */
@Service
public class Retention extends BackgroundWork {
    private static final Duration HOURLY = Duration.ofHours(1);
    private static final Duration LOG_CAP_INTERVAL = Duration.ofMinutes(1);

    private final Config config;
    private final Db db;
    private final OutboxRepository outboxRepository;
    private final MoveOverWorker moveOverWorker;
    /** Null on ClickHouse, whose tables expire by themselves. */
    private final @Nullable TelemetryRetention telemetryRetention;
    private final List<AutoCloseable> workers = new ArrayList<>();

    Retention(Config config, Db db, OutboxRepository outboxRepository, MoveOverWorker moveOverWorker,
            ObjectProvider<TelemetryRetention> telemetryRetention) {
        this.config = config;
        this.db = db;
        this.outboxRepository = outboxRepository;
        this.moveOverWorker = moveOverWorker;
        this.telemetryRetention = telemetryRetention.getIfAvailable();
    }

    @Override
    protected void begin() {
        RetentionSettings settings = config.retention();
        int telemetryDays = 0;
        if (db.telemetry() != null) {
            Window window = db.duckDb() == null ? settings.sqlite() : settings.duckDb();
            telemetryDays = window.days();
            telemetry(window);
            logCap(settings.maxLogRecords());
        }
        Window recordings = settings.recordings();
        if (recordings.forever()) {
            Log.info("Session recording disk cleanup disabled (SESSION_RECORDING_RETENTION_DAYS=0)");
        } else {
            files("session recording disk cleanup", "recordings", "recordings", recordings);
        }
        Window profiles = settings.profiles();
        if (profiles.forever()) {
            Log.info("Profile raw archive disk cleanup disabled (PROFILE_RETENTION_DAYS=0)");
        } else if (config.files().keepProfiles()) {
            files("profile raw archive disk cleanup", "profile_archives", "profiles", profiles);
        }
        Window screenshots = settings.screenshots();
        if (!screenshots.forever()) {
            files("synthetics screenshot disk cleanup", "synthetics_artifacts", "synthetics", screenshots);
        }
        workers.add(PruneWorker.start(db, "notification_outbox", 
                () -> outboxRepository.pruneTerminal(Instant.now().minus(Duration.ofDays(7)), Instant.now().minus(Duration.ofDays(30)))));
        Periodic moveOver = moveOverWorker.start(config.moveOver(), telemetryDays);
        if (moveOver != null) {
            workers.add(moveOver);
        }
    }

    private void telemetry(Window window) {
        if (window.forever()) {
            Log.info("Telemetry retention disabled (%s=0)", window.variable());
            // Folding histogram rows is not retention: without it every read of a long range merges minute rows for good.
            workers.add(Periodic.start("telemetry upkeep", HOURLY, worker -> Monitoring.runTask("retention.histograms", () -> {
                telemetryRetention.compactHistograms();
                telemetryRetention.reclaimDisk(worker::stopping);
            })));
            return;
        }
        Log.info("Starting telemetry retention worker (TTL: %d days, interval: 1h0m0s, via %s)", window.days(), window.variable());
        workers.add(Periodic.start("telemetry retention", HOURLY, worker -> Monitoring.runTask("retention.telemetry",
                () -> telemetryRetention.prune(window.days(), worker::stopping))));
    }

    private void logCap(int maxRows) {
        if (maxRows == 0) {
            return;
        }
        Log.info("Starting log_records row cap worker (max rows: %d, interval: 1m0s)", maxRows);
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

    private void files(String what, String task, String subdirectory, Window window) {
        if (!config.files().areLocal()) {
            return;
        }
        Path directory = Path.of(config.files().path()).toAbsolutePath().normalize().resolve(subdirectory);
        if (!FileCleanup.isDedicated(directory)) {
            Log.error("retention: refusing to clean shallow " + subdirectory + " dir \"" + directory
                    + "\": set STORAGE_PATH to a dedicated directory", null);
            return;
        }
        Log.info("Starting %s worker (TTL: %d days, dir: %s)", what, window.days(), directory);
        workers.add(Periodic.start(what, HOURLY, new FileCleanup(task, directory, window.days())::run));
    }

    @Override
    protected void end() {
        for (AutoCloseable worker : workers) {
            try {
                worker.close();
            } catch (Exception e) {
                Log.error("stopping retention", e);
            }
        }
    }
}
