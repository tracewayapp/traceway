package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.telemetry.store.EmbeddedRepositories;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.MonitorDatabase;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.read.LogReads;
import com.tracewayapp.traceway.telemetry.read.SessionReads;
import com.tracewayapp.traceway.telemetry.read.SqliteLogReads;
import com.tracewayapp.traceway.telemetry.read.SqliteSessionReads;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Fresh SQLite databases with the repositories of sessions and logs. */
public final class TelemetryDatabase implements AutoCloseable {
    private final MonitorDatabase databases;

    public TelemetryDatabase(Path dir) {
        databases = new MonitorDatabase(dir);
        EmbeddedRepositories.register(Storage.SQLITE);
        Repositories.register(LogReads.class, new SqliteLogReads());
        Repositories.register(SessionReads.class, new SqliteSessionReads());
    }

    /** What an SDK logs as an event of a browser session. */
    public static LogRecord event(UUID project, String session, String name, Instant at, Map<String, String> attributes) {
        Map<String, String> all = new HashMap<>(attributes);
        all.put("event.name", name);
        if (!session.isEmpty()) {
            all.put("session.id", session);
        }
        return new LogRecord(UUID.randomUUID(), project, at, "", "", 0, "", 9, "", "", "", Map.of(), "", "", "", Map.of(), all);
    }

    @Override
    public void close() {
        databases.close();
    }
}
