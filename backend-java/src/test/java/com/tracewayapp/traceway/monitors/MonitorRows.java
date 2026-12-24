package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import java.time.Instant;
import java.util.UUID;

/** Writes projects and monitors to a migrated main database, and reads what became of them. */
public final class MonitorRows {
    private final Parts parts;
    private final Db db;

    public MonitorRows(Parts parts) {
        this.parts = parts;
        this.db = parts.db();
    }

    void project(UUID id) {
        db.transaction(tx -> tx.createUpdate("INSERT INTO projects (id, name, token, framework, created_at)"
                + " VALUES (:id, 'monitors', :token, 'opentelemetry', :now)")
                .bind("id", id).bind("token", id.toString()).bind("now", Instant.now()).execute());
    }

    public SyntheticCheck check(UUID project, String type, String config, int intervalSeconds, int failureThreshold, Instant nextRunAt) {
        Instant now = Instant.now();
        SyntheticCheck check = new SyntheticCheck(0, project, "test check", type, true, intervalSeconds, 5, new RawJson(config),
                failureThreshold, "unknown", 0, null, null, nextRunAt, now, now);
        return check.withId(db.transaction(tx -> parts.get(SyntheticCheckRepository.class).create(tx, check)));
    }

    /** A monitor of a project of its own. */
    public SyntheticCheck check(Instant now) {
        UUID project = UUID.randomUUID();
        project(project);
        return check(project, "http", "{}", 60, 1, now);
    }

    public CheckRun enqueue(SyntheticCheck check, Instant now) {
        return db.transaction(tx -> {
            int id = parts.get(CheckRunRepository.class).enqueue(tx, CheckRun.queued(check, now, now.plusSeconds(60), now));
            return parts.get(CheckRunRepository.class).findById(tx, id).orElseThrow();
        });
    }

    public String status(CheckRun run) {
        return db.transaction(tx -> parts.get(CheckRunRepository.class).findById(tx, run.id())).orElseThrow().status();
    }
}
