package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.PostgresSchema;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;

import java.time.Instant;
import java.util.UUID;

/** Monitor rows in the PostgreSQL main database a test installed. */
public final class PostgresMonitors {
    private PostgresMonitors() {}

    public static void migrate() {
        PostgresSchema.migrate(Db.main());
        MonitorDatabase.registerMain();
    }

    public static SyntheticCheck check(Instant now) {
        UUID project = UUID.randomUUID();
        MonitorDatabase.createProject(project);
        return MonitorDatabase.check(project, "http", "{}", 60, 1, now);
    }

    public static CheckRun enqueue(SyntheticCheck check, Instant now) {
        return Db.transaction(tx -> {
            int id = CheckRunRepository.get().enqueue(tx, CheckRun.queued(check, now, now.plusSeconds(60), now));
            return CheckRunRepository.get().findById(tx, id).orElseThrow();
        });
    }

    public static String status(CheckRun run) {
        return Db.transaction(tx -> CheckRunRepository.get().findById(tx, run.id())).orElseThrow().status();
    }
}
