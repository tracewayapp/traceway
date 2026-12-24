package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Fresh databases with one project, and shortcuts to the monitor tables. */
public final class MonitorDatabase implements AutoCloseable {
    public final UUID project = UUID.randomUUID();
    public final Parts parts;
    public final Db db;
    private final MonitorRows monitors;
    private final HikariDataSource main;
    private final HikariDataSource telemetry;

    public MonitorDatabase(Path dir) {
        main = sqlite(dir.resolve("main.db"));
        telemetry = sqlite(dir.resolve("telemetry.db"));
        Database mainDb = new Database("main", Dialect.SQLITE, main, Database.TimeText.GO_STRING);
        Database telemetryDb = new Database("telemetry", Dialect.SQLITE, telemetry, Database.TimeText.FIXED_NANO);
        db = Db.of(Storage.SQLITE, mainDb, telemetryDb, null);
        try {
            db.migrate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        parts = Parts.of(db);
        monitors = new MonitorRows(parts);
        monitors.project(project);
    }

    /** One connection, like the server's main database. */
    private static HikariDataSource sqlite(Path file) {
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        SQLiteDataSource source = new SQLiteDataSource(config);
        source.setUrl("jdbc:sqlite:" + file);
        HikariDataSource pool = new HikariDataSource();
        pool.setDataSource(source);
        pool.setMaximumPoolSize(1);
        return pool;
    }

    public SyntheticCheck check(String type, String config, int intervalSeconds, int failureThreshold, Instant nextRunAt) {
        return monitors.check(project, type, config, intervalSeconds, failureThreshold, nextRunAt);
    }

    public SyntheticCheck reload(SyntheticCheck check) {
        return db.transaction(tx -> parts.get(SyntheticCheckRepository.class).findById(tx, check.id())).orElseThrow();
    }

    /** Queues a run and returns it with its id. */
    public CheckRun enqueue(SyntheticCheck check, Instant scheduledFor, Instant expiresAt) {
        return db.transaction(tx -> {
            int id = parts.get(CheckRunRepository.class).enqueue(tx, CheckRun.queued(check, scheduledFor, expiresAt, scheduledFor));
            return parts.get(CheckRunRepository.class).findById(tx, id).orElseThrow();
        });
    }

    public void claim(CheckRun run, String owner, Instant now) {
        if (!db.transaction(tx -> parts.get(CheckRunRepository.class).claim(tx, run.id(), owner, now))) {
            throw new AssertionError("run " + run.id() + " could not be claimed");
        }
    }

    public List<CheckRun> runs() {
        return db.transaction(tx -> tx.createQuery("SELECT id, check_id, project_id, check_type, status, scheduled_for, expires_at, "
                + "claimed_at, claimed_by, created_at FROM check_runs ORDER BY id").mapTo(CheckRun.class).list());
    }

    public List<CheckResult.Entry> results(SyntheticCheck check) {
        return parts.get(CheckResultRepository.class).findByCheck(project, check.id(), Instant.EPOCH, Instant.now().plusSeconds(86400), "", 1, 100).entries();
    }

    public HikariDataSource mainPool() {
        return main;
    }

    @Override
    public void close() {
        main.close();
        telemetry.close();
    }
}
