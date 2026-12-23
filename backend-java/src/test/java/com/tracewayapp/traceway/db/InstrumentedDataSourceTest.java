package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.Recorder;
import com.tracewayapp.traceway.monitoring.TestSpans;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import org.jdbi.v3.core.JdbiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstrumentedDataSourceTest {
    private Recorder recorder;
    private Database database;

    @BeforeEach
    void open() {
        recorder = new Recorder();
        SQLiteDataSource sqlite = new SQLiteDataSource();
        sqlite.setUrl("jdbc:sqlite::memory:");
        HikariConfig config = new HikariConfig();
        config.setDataSource(sqlite);
        config.setMaximumPoolSize(1);
        database = new Database("main", Dialect.SQLITE,
                new InstrumentedDataSource(new HikariDataSource(config), Dialect.SQLITE, "main"), Database.TimeText.GO_STRING);
        database.withHandle(h -> h.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT UNIQUE)"));
    }

    @AfterEach
    void close() throws Exception {
        database.close();
        recorder.close();
    }

    private void insert(org.jdbi.v3.core.Handle h, String name) {
        h.createUpdate("INSERT INTO items (name) VALUES (:name)").bind("name", name).execute();
    }

    @Test
    void statementsWithoutAParentAreNotTraced() {
        assertEquals(List.of(), recorder.spanNames());
    }

    @Test
    void statementsAreChildrenOfTheTask() throws Exception {
        Monitoring.runTask("task", () -> database.withHandle(h -> {
            insert(h, "a");
            return h.createQuery("SELECT name FROM items").mapTo(String.class).list();
        }));

        assertEquals(List.of("INSERT items", "SELECT items", "task"), recorder.spanNames());
        var select = recorder.span("SELECT items");
        assertEquals(recorder.span("task").getSpanId(), select.getParentSpanId());
        assertEquals(SpanKind.CLIENT, select.getKind());
        assertEquals("sqlite", TestSpans.text(select, "db.system.name"));
        assertEquals("main", TestSpans.text(select, "db.namespace"));
        assertEquals("SELECT", TestSpans.text(select, "db.operation.name"));
        assertEquals("items", TestSpans.text(select, "db.collection.name"));
        assertEquals("SELECT name FROM items", TestSpans.text(select, "db.query.text"));
    }

    @Test
    void repeatedStatementsOfATransactionFold() throws Exception {
        Monitoring.runTask("task", () -> database.inTransaction(h -> {
            try (var _ = Monitoring.startSpan("work")) {
                insert(h, "a");
                insert(h, "b");
            }
            insert(h, "c");
            for (int i = 0; i < 2; i++) {
                h.createQuery("SELECT name FROM items").mapTo(String.class).list();
            }
            return null;
        }));

        assertEquals(List.of("work", "INSERT items", "SELECT items", "task"), recorder.spanNames());
        var insert = recorder.span("INSERT items");
        assertEquals(3, TestSpans.number(insert, "db.operation.batch.size"));
        assertEquals(2, TestSpans.number(recorder.span("SELECT items"), "db.operation.batch.size"));
        assertEquals(recorder.span("task").getSpanId(), insert.getParentSpanId(), "a transaction belongs to where it began");
    }

    @Test
    void openReadKeepsItsOwnSpan() throws Exception {
        Monitoring.runTask("task", () -> database.inTransaction(h -> {
            insert(h, "a");
            insert(h, "b");
            try (var rows = h.createQuery("SELECT name FROM items").mapTo(String.class).stream()) {
                rows.forEach(name -> h.createQuery("SELECT name FROM items").mapTo(String.class).list());
            }
            return null;
        }));

        var reads = recorder.spans().stream().filter(s -> s.getName().equals("SELECT items")).toList();
        assertEquals(2, reads.size(), "the open read, and the nested ones folded together");
        assertEquals(2, TestSpans.number(reads.getFirst(), "db.operation.batch.size"));
        assertNull(TestSpans.number(reads.getLast(), "db.operation.batch.size"));
    }

    @Test
    void jdbcBatchIsOneSpan() throws Exception {
        Monitoring.runTask("task", () -> database.withHandle(h -> {
            var batch = h.prepareBatch("INSERT INTO items (name) VALUES (?)");
            batch.add("a").add("b").add("c");
            return batch.execute();
        }));
        assertEquals(3, TestSpans.number(recorder.span("INSERT items"), "db.operation.batch.size"));
    }

    @Test
    void requestsCanOptOut() throws Exception {
        Monitoring.runTask("task", () -> {
            try (Scope _ = Monitoring.withoutStatements()) {
                database.inTransaction(h -> {
                    insert(h, "a");
                    return null;
                });
            }
        });
        assertEquals(List.of("task"), recorder.spanNames());
    }

    @Test
    void failuresReadLikeTheGoDriverAndMarkOnlyTheStatement() throws Exception {
        Monitoring.runTask("task", () -> {
            var missing = assertThrows(JdbiException.class,
                    () -> database.withHandle(h -> h.createQuery("SELECT 1 FROM absent").mapTo(String.class).list()));
            assertEquals("SQL logic error: no such table: absent (1)", missing.getMessage());
            var duplicate = assertThrows(JdbiException.class, () -> database.withHandle(h -> {
                insert(h, "secret");
                insert(h, "secret");
                return null;
            }));
            assertEquals("constraint failed: UNIQUE constraint failed: items.name (2067)", duplicate.getMessage());
            assertTrue(Database.isUniqueViolation(duplicate));
        });

        var select = recorder.span("SELECT absent");
        assertEquals(StatusCode.ERROR, select.getStatus().getStatusCode());
        assertEquals("SQL logic error: no such table: absent (1)", select.getStatus().getDescription());
        assertEquals(0, select.getEvents().size());
        assertEquals(StatusCode.UNSET, recorder.span("task").getStatus().getStatusCode());
    }

    @Test
    void numbersPostgresPlaceholders() {
        assertEquals("SELECT '?' FROM t WHERE a = $1 AND b ? $2",
                InstrumentedDataSource.numbered("SELECT '?' FROM t WHERE a = ? AND b ?? ?"));
    }

    @Test
    void clickHouseErrorsReadLikeTheNativeClient() {
        assertEquals("code: 60, message: Unknown table expression identifier 'x' in scope SELECT * FROM x",
                DriverErrors.clickHouse(60, "Code: 60. DB::Exception: Unknown table expression identifier 'x' in scope SELECT * FROM x. (UNKNOWN_TABLE) (version 25.8.1.1 (official build))"));
        assertEquals("nginx says no", DriverErrors.clickHouse(null, "nginx says no"));
    }
}
