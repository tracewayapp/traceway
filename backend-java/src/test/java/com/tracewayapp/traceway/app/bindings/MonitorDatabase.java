package com.tracewayapp.traceway.app.bindings;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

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

    /** Gives the project an organization, and returns its id. */
    public int organization() {
        return db.transaction(() -> {
            int id = db.main().jdbc().sql("INSERT INTO organizations (name) VALUES ('Shop') RETURNING id")
                    .query(Integer.class).single();
            db.main().jdbc().sql("UPDATE projects SET organization_id = :organization WHERE id = :project")
                    .param("organization", id).param("project", project).update();
            return id;
        });
    }

    public int user() {
        return db.transaction(() -> db.main().jdbc()
                .sql("INSERT INTO users (email, name, password) VALUES ('ada@example.com', 'Ada', '') RETURNING id")
                .query(Integer.class).single());
    }

    public SyntheticCheck reload(SyntheticCheck check) {
        return db.transaction(() -> parts.get(SyntheticCheckRepository.class).findById(check.id())).orElseThrow();
    }

    /** Queues a run and returns it with its id. */
    public CheckRun enqueue(SyntheticCheck check, Instant scheduledFor, Instant expiresAt) {
        return db.transaction(() -> {
            int id = parts.get(CheckRunRepository.class).enqueue(CheckRun.queued(check, scheduledFor, expiresAt, scheduledFor));
            return parts.get(CheckRunRepository.class).findById(id).orElseThrow();
        });
    }

    public void claim(CheckRun run, String owner, Instant now) {
        if (!db.transaction(() -> parts.get(CheckRunRepository.class).claim(run.id(), owner, now))) {
            throw new AssertionError("run " + run.id() + " could not be claimed");
        }
    }

    public List<CheckRun> runs() {
        return db.transaction(() -> db.main().jdbc().sql("SELECT id, check_id, project_id, check_type, status, scheduled_for, expires_at, "
                + "claimed_at, claimed_by, created_at FROM check_runs ORDER BY id").query(CheckRun.class).list());
    }

    public List<CheckResult.Entry> results(SyntheticCheck check) {
        return parts.get(CheckResultRepository.class)
                .findByCheck(project, check.id(), Instant.EPOCH, Instant.now().plusSeconds(86400), "", 100, 0).entries();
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
