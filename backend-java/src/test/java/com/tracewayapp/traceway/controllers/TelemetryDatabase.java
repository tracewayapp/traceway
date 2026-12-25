package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Fresh databases of an embedded store, and the parts of a server on them. */
public final class TelemetryDatabase implements AutoCloseable {
    public final Parts parts;
    public final Db db;

    public TelemetryDatabase(Path dir, Storage storage) {
        Config config = new Config(storage, name -> name.equals("SQLITE_PATH") ? dir.resolve("traceway.db").toString() : "");
        try {
            db = Db.open(config);
            db.migrate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        parts = Parts.of(config, db);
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
        try {
            db.main().close();
            if (db.duckDb() == null) {
                db.telemetry().close();
            } else {
                db.duckDb().close();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
