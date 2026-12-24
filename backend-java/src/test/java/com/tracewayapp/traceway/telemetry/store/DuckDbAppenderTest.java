package com.tracewayapp.traceway.telemetry.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.telemetry.TelemetryDatabase;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The scenarios of {@code duckdb/appender_test.go}, and how values are kept. */
class DuckDbAppenderTest {
    private static final UUID ID = UUID.randomUUID();
    /** In the hour that a clock change skips in Europe. */
    private static final Instant SKIPPED = Instant.parse("2026-03-29T02:30:00.123456789Z");

    private TelemetryDatabase database;
    private Parts parts;
    private Db db;

    @BeforeEach
    void open(@TempDir Path directory) {
        database = new TelemetryDatabase(directory, Storage.DUCKDB);
        parts = database.parts;
        db = database.db;
        db.telemetry().useHandle(handle -> handle.execute("CREATE TABLE probe (id VARCHAR NOT NULL, n BIGINT, big UBIGINT,"
                + " part DOUBLE, stored TIMESTAMP, raw BLOB, note VARCHAR DEFAULT 'none')"));
    }

    @AfterEach
    void close() {
        database.close();
    }

    private List<Object[]> append(Object[]... rows) {
        return parts.get(DuckDbAppender.class).append(new TableRows<Object[]>("probe", "id, n, big, part, stored, raw", row -> row), List.of(rows));
    }

    private static Object[] row(Object id, Object n) {
        return new Object[] {id, n, null, null, null, null};
    }

    private String text(String column) {
        return db.telemetry().withHandle(handle -> handle.createQuery("SELECT string_agg(CAST(" + column
                + " AS VARCHAR), ',' ORDER BY id) FROM probe").mapTo(String.class).one());
    }

    @Test
    void keepsRowsAroundARejectedOne() {
        long before = IngestCounters.droppedRows().getOrDefault("probe", 0L);
        Object[] text = row("bad", "not a number");
        Object[] missing = row(null, 2);
        assertEquals(List.of(text, missing), append(row("first", 1), text, missing, row("last", 3L)));
        assertEquals("first,last", text("id"));
        assertEquals("1,3", text("n"));
        assertEquals(before + 2, IngestCounters.droppedRows().get("probe"));
    }

    @Test
    void countsABatchThatCannotStart() {
        long before = IngestCounters.insertFailures();
        TableRows<String> nowhere = new TableRows<>("missing_table", "id", id -> new Object[] {id});
        assertThrows(TelemetryWriteException.class, () -> parts.get(DuckDbAppender.class).append(nowhere, List.of("a")));
        assertEquals(before + 1, IngestCounters.insertFailures());
    }

    @Test
    void keepsValuesOfEveryType() {
        append(new Object[] {ID, true, -1L, -0.0, SKIPPED, new byte[] {0, 1, -1}});
        assertEquals(List.of(ID.toString(), "1", "18446744073709551615", "-0.0", "2026-03-29 02:30:00.123456", "\\x00\\x01\\xFF", "none"),
                Arrays.stream("id n big part stored raw note".split(" ")).map(this::text).toList());
        assertEquals(Instant.parse("2026-03-29T02:30:00.123456Z"),
                db.telemetry().withHandle(handle -> handle.createQuery("SELECT stored FROM probe").mapTo(Instant.class).one()));
    }

    @Test
    void aStatementReplacesARow() {
        String upsert = "INSERT OR REPLACE INTO slow_endpoints (project_id, endpoint, offset_ms, reason) VALUES (?, ?, ?, ?)";
        parts.get(EmbeddedInserts.class).run(upsert, List.of(1, 2), n -> new Object[] {ID, "GET /", n * 100, "slow"});
        assertEquals(Map.of("n", 1L, "offset_ms", 200L), db.telemetry().withHandle(handle -> handle
                .createQuery("SELECT COUNT(*) AS n, MAX(offset_ms) AS offset_ms FROM slow_endpoints").mapToMap().one()));
    }
}
