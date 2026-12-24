package com.tracewayapp.traceway.ops.retention;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.telemetry.TelemetryDatabase;
import com.tracewayapp.traceway.telemetry.OnEmbeddedStores;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@OnEmbeddedStores
class TelemetryRetentionTest {
    @TempDir
    Path directory;
    private final Storage storage;
    private TelemetryDatabase database;
    private Parts parts;
    private Db db;

    TelemetryRetentionTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open() {
        database = new TelemetryDatabase(directory, storage);
        parts = database.parts;
        db = database.db;
    }

    @AfterEach
    void close() throws Exception {
        database.close();
    }

    private void log(Instant time) {
        db.telemetry().useHandle(handle -> handle.createUpdate("INSERT INTO log_records (id, project_id, timestamp) VALUES (:id, :id, :time)")
                .bind("id", UUID.randomUUID().toString()).bind("time", time).execute());
    }

    private int logs() {
        return db.telemetry().withHandle(handle -> handle.createQuery("SELECT COUNT(*) FROM log_records").mapTo(Integer.class).one());
    }

    @Test
    void deletesWhatIsOlderThanTheWindow() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(30));
        log(cutoff.minus(Duration.ofDays(15)));
        log(cutoff.minusSeconds(1));
        log(cutoff.plusSeconds(5));
        log(Instant.now());
        parts.get(TelemetryRetention.class).prune(30, () -> false);
        assertEquals(2, logs());
    }

    @Test
    void deletesNothingOnceTheServerStops() {
        log(Instant.now().minus(Duration.ofDays(45)));
        parts.get(TelemetryRetention.class).prune(30, () -> true);
        assertEquals(1, logs());
    }

    @Test
    void theCapKeepsTheNewestRowsAndTiesAtTheBoundary() {
        Instant now = Instant.now();
        for (int i = 0; i < 15; i++) {
            log(now.minusSeconds(i));
        }
        assertEquals(0, parts.get(TelemetryRetention.class).capLogRecords(15));
        assertEquals(0, parts.get(TelemetryRetention.class).capLogRecords(20));
        assertEquals(5, parts.get(TelemetryRetention.class).capLogRecords(10));
        log(now.minusSeconds(9));
        assertEquals(0, parts.get(TelemetryRetention.class).capLogRecords(10));
        assertEquals(11, logs());
    }
}
