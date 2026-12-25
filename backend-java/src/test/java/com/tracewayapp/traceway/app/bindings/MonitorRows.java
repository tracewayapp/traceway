package com.tracewayapp.traceway.app.bindings;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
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
        db.transaction(() -> db.main().jdbc().sql("INSERT INTO projects (id, name, token, framework, created_at)"
                + " VALUES (:id, 'monitors', :token, 'opentelemetry', :now)")
                .param("id", id).param("token", id.toString()).param("now", Instant.now()).update());
    }

    public SyntheticCheck check(UUID project, String type, String config, int intervalSeconds, int failureThreshold, Instant nextRunAt) {
        Instant now = Instant.now();
        SyntheticCheck check = new SyntheticCheck(0, project, "test check", type, true, intervalSeconds, 5, new RawJson(config),
                failureThreshold, "unknown", 0, null, null, nextRunAt, now, now);
        return check.withId(db.transaction(() -> parts.get(SyntheticCheckRepository.class).create(check)));
    }

    /** A monitor of a project of its own. */
    public SyntheticCheck check(Instant now) {
        UUID project = UUID.randomUUID();
        project(project);
        return check(project, "http", "{}", 60, 1, now);
    }

    public CheckRun enqueue(SyntheticCheck check, Instant now) {
        return db.transaction(() -> {
            int id = parts.get(CheckRunRepository.class).enqueue(CheckRun.queued(check, now, now.plusSeconds(60), now));
            return parts.get(CheckRunRepository.class).findById(id).orElseThrow();
        });
    }

    public String status(CheckRun run) {
        return db.transaction(() -> parts.get(CheckRunRepository.class).findById(run.id())).orElseThrow().status();
    }
}
