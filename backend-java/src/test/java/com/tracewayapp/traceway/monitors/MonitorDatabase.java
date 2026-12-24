package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.IncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.SqlCheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.SqlCheckRunRepository;
import com.tracewayapp.traceway.monitors.store.SqlIncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.SqlSyntheticCheckRepository;
import com.tracewayapp.traceway.monitors.store.EmbeddedCheckResultRepository;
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
    private final HikariDataSource main;
    private final HikariDataSource telemetry;

    public MonitorDatabase(Path dir) {
        main = sqlite(dir.resolve("main.db"));
        telemetry = sqlite(dir.resolve("telemetry.db"));
        Database mainDb = new Database("main", Dialect.SQLITE, main, Database.TimeText.GO_STRING);
        Database telemetryDb = new Database("telemetry", Dialect.SQLITE, telemetry, Database.TimeText.FIXED_NANO);
        Db.install(mainDb, telemetryDb, null, Storage.SQLITE);
        try {
            Db.migrate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        Repositories.register(CheckResultRepository.class, new EmbeddedCheckResultRepository(EmbeddedDialect.of(Storage.SQLITE)));
        registerMain();
        createProject(project);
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

    static void registerMain() {
        Repositories.register(SyntheticCheckRepository.class, new SqlSyntheticCheckRepository());
        Repositories.register(CheckRunRepository.class, new SqlCheckRunRepository());
        Repositories.register(CheckIncidentRepository.class, new SqlCheckIncidentRepository());
        Repositories.register(IncidentUpdateRepository.class, new SqlIncidentUpdateRepository());
    }

    static void createProject(UUID id) {
        Db.transaction(tx -> tx.createUpdate("INSERT INTO projects (id, name, token, framework, created_at) VALUES (:id, 'monitors', :token, 'opentelemetry', :now)")
                .bind("id", id).bind("token", id.toString()).bind("now", Instant.now()).execute());
    }

    public SyntheticCheck check(String type, String config, int intervalSeconds, int failureThreshold, Instant nextRunAt) {
        return check(project, type, config, intervalSeconds, failureThreshold, nextRunAt);
    }

    static SyntheticCheck check(UUID project, String type, String config, int intervalSeconds, int failureThreshold, Instant nextRunAt) {
        Instant now = Instant.now();
        SyntheticCheck check = new SyntheticCheck(0, project, "test check", type, true, intervalSeconds, 5, new RawJson(config),
                failureThreshold, "unknown", 0, null, null, nextRunAt, now, now);
        return check.withId(Db.transaction(tx -> SyntheticCheckRepository.get().create(tx, check)));
    }

    public SyntheticCheck reload(SyntheticCheck check) {
        return Db.transaction(tx -> SyntheticCheckRepository.get().findById(tx, check.id())).orElseThrow();
    }

    /** Queues a run and returns it with its id. */
    public CheckRun enqueue(SyntheticCheck check, Instant scheduledFor, Instant expiresAt) {
        return Db.transaction(tx -> {
            int id = CheckRunRepository.get().enqueue(tx, CheckRun.queued(check, scheduledFor, expiresAt, scheduledFor));
            return CheckRunRepository.get().findById(tx, id).orElseThrow();
        });
    }

    public void claim(CheckRun run, String owner, Instant now) {
        if (!Db.transaction(tx -> CheckRunRepository.get().claim(tx, run.id(), owner, now))) {
            throw new AssertionError("run " + run.id() + " could not be claimed");
        }
    }

    public List<CheckRun> runs() {
        return Db.transaction(tx -> tx.createQuery("SELECT id, check_id, project_id, check_type, status, scheduled_for, expires_at, "
                + "claimed_at, claimed_by, created_at FROM check_runs ORDER BY id").mapTo(CheckRun.class).list());
    }

    public List<CheckResult.Entry> results(SyntheticCheck check) {
        return CheckResultRepository.get().findByCheck(project, check.id(), Instant.EPOCH, Instant.now().plusSeconds(86400), "", 1, 100).entries();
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
