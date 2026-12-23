package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.alerting.AlertStores;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.read.EmbeddedHistogramReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedSliReads;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import com.tracewayapp.traceway.telemetry.read.SliReads;
import com.tracewayapp.traceway.telemetry.store.EmbeddedRepositories;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Fresh databases with every telemetry repository of an embedded store. */
public final class TelemetryDatabase implements AutoCloseable {
    public TelemetryDatabase(Path dir, Storage storage) {
        try {
            Db.init(new Config(storage, name -> name.equals("SQLITE_PATH") ? dir.resolve("traceway.db").toString() : ""));
            Db.migrate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        EmbeddedDialect dialect = EmbeddedDialect.of(storage);
        EmbeddedRepositories.register(storage);
        new TelemetryModule().init(null);
        Repositories.register(HistogramReads.class, new EmbeddedHistogramReads(dialect));
        Repositories.register(SliReads.class, new EmbeddedSliReads(dialect));
        AlertStores.register(storage);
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
            Db.main().close();
            if (Db.duckDb() == null) {
                Db.telemetry().close();
            } else {
                Db.duckDb().close();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
