package com.tracewayapp.traceway.ops.moveover;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.monitors.MonitorDatabase;
import com.tracewayapp.traceway.ops.moveover.MoveOverProgress.Day;
import com.tracewayapp.traceway.ops.moveover.MoveOverProgress.State;
import com.tracewayapp.traceway.telemetry.store.AiTraceRepository;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.SpanRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteAiTraceRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteEndpointRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteSpanRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteTaskRepository;
import com.tracewayapp.traceway.telemetry.store.TaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MoveOverTest {
    private static final Instant TODAY = LocalDate.now(ZoneOffset.UTC).atTime(10, 0).toInstant(ZoneOffset.UTC);
    private static final Map<String, Integer> ONE_DAY = Map.of("endpoints_v2", 1, "tasks_v2", 1, "exceptions_v2", 1, "spans_v2", 5);

    @TempDir
    Path directory;
    private MonitorDatabase database;
    private final UUID project = UUID.randomUUID();

    @BeforeEach
    void open() {
        database = new MonitorDatabase(directory);
        Repositories.register(SpanRepository.class, new SqliteSpanRepository());
        Repositories.register(EndpointRepository.class, new SqliteEndpointRepository());
        Repositories.register(TaskRepository.class, new SqliteTaskRepository());
        Repositories.register(AiTraceRepository.class, new SqliteAiTraceRepository());
        Repositories.register(ExceptionRepository.class, new SqliteExceptionRepository());
    }

    @AfterEach
    void close() throws Exception {
        database.close();
    }

    private static void insert(String table, Map<String, Object> row) {
        List<String> columns = List.copyOf(row.keySet());
        Db.telemetry().useHandle(handle -> {
            var update = handle.createUpdate("INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES (:"
                    + String.join(", :", columns) + ")");
            row.forEach((column, value) -> update.bind(column, value instanceof Instant time ? SqlTimes.fixedNano(time)
                    : value instanceof Number number ? number : value.toString()));
            update.execute();
        });
    }

    private static UUID padded(int repeated) {
        return new UUID(0, repeated * 0x0101010101010101L);
    }

    /** One request as the released ingest stored it: an endpoint, a task below it, their spans and an error in the task. */
    private void seedDay(Instant at) {
        UUID trace = UUID.randomUUID();
        UUID task = padded(0x7a);
        UUID endpointSpan = padded(0xe1);
        String attributes = "{\"traceway.otel.trace_id\":\"" + LegacyMapper.hex(trace) + "\",\"http.route\":\"/checkout\"}";
        insert("endpoints", Map.of("id", trace, "project_id", project, "endpoint", "GET /checkout", "duration", 1_000_000_000L,
                "recorded_at", at, "status_code", 500, "attributes", attributes, "server_name", "gateway",
                "distributed_trace_id", trace, "span_id", endpointSpan));
        insert("tasks", Map.of("id", task, "project_id", project, "task_name", "settle", "duration", 60_000_000_000L,
                "recorded_at", at.plusSeconds(60), "attributes", attributes, "server_name", "worker",
                "distributed_trace_id", trace, "span_id", task));
        seedSpan(padded(0xb1), trace, endpointSpan, "SELECT orders", at);
        seedSpan(padded(0xc1), trace, endpointSpan, "publish settle", at);
        seedSpan(padded(0x7b), task, task, "UPDATE ledger", at);
        insert("exception_stack_traces", Map.of("id", UUID.randomUUID(), "project_id", project, "trace_id", task, "trace_type", "task",
                "exception_hash", "ledger-locked", "stack_trace", "LockError: ledger", "recorded_at", at.plusSeconds(1),
                "distributed_trace_id", trace));
    }

    private void seedSpan(UUID id, UUID owner, UUID parent, String name, Instant at) {
        insert("spans", Map.of("id", id, "trace_id", owner, "project_id", project, "name", name, "start_time", at,
                "duration", 1_000_000L, "recorded_at", at, "parent_span_id", parent, "attributes", "{\"db.system\":\"postgresql\"}"));
    }

    private static void assertRows(Map<String, Integer> expected, int days) {
        expected.forEach((table, rows) -> {
            int found = Db.telemetry().withHandle(handle ->
                    handle.createQuery("SELECT COUNT(*) FROM " + table).mapTo(Integer.class).one());
            assertEquals(rows * days, found, table);
        });
    }

    private static MoveOver moveOver(MoveOverProgress progress, int workers, LocalDate oldest) {
        return new MoveOver(new SqliteLegacyRepository(), progress, Clock.systemUTC(), 2, workers, oldest);
    }

    private static LocalDate day(Instant time) {
        return time.atOffset(ZoneOffset.UTC).toLocalDate();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void bringsHistoryIntoTheV2Tables(int workers) {
        for (int age = 0; age < 3; age++) {
            seedDay(TODAY.minusSeconds(age * 86_400L));
        }
        MoveOverProgress progress = new MoveOverProgress.Sql();
        LocalDate yesterday = day(TODAY).minusDays(1);
        moveOver(progress, workers, yesterday).run(() -> false);
        assertRows(ONE_DAY, 2);
        assertEquals(8, progress.find().size());
        assertTrue(progress.find().stream().allMatch(day -> day.state() == State.DONE
                && day.rows() == (day.table().equals("spans") ? 3 : 1) && !day.day().isBefore(yesterday)));

        moveOver(progress, workers, yesterday).run(() -> false);
        assertRows(ONE_DAY, 2);

        // A day that was interrupted is finished without writing its first rows twice.
        for (Day done : progress.find()) {
            progress.save(new Day(done.table(), done.day(), State.STARTED, 0));
        }
        Db.telemetry().useHandle(handle -> handle.execute("DELETE FROM spans_v2 WHERE name = 'UPDATE ledger'"));
        moveOver(progress, workers, null).run(() -> false);
        assertRows(ONE_DAY, 3);
    }

    @Test
    void aFullSecondIsPagedWithoutLosingRows() {
        for (int i = 0; i < 7; i++) {
            seedSpan(UUID.randomUUID(), UUID.randomUUID(), padded(1), "same second", TODAY);
        }
        moveOver(new MoveOverProgress.Sql(), 1, null).run(() -> false);
        assertRows(Map.of("spans_v2", 7), 1);
    }

    @ParameterizedTest
    @EnumSource(State.class)
    void aFailureToSaveProgressIsResumable(State failing) {
        seedDay(TODAY);
        MoveOverProgress saved = new MoveOverProgress.Sql();
        MoveOverProgress broken = new MoveOverProgress() {
            @Override
            public List<Day> find() {
                return saved.find();
            }

            @Override
            public void save(Day day) {
                if (day.state() == failing) {
                    throw new IllegalStateException("progress store unavailable");
                }
                saved.save(day);
            }
        };
        assertThrows(IllegalStateException.class, () -> moveOver(broken, 1, null).run(() -> false));
        if (failing == State.STARTED) {
            assertEquals(List.of(), saved.find());
            assertRows(Map.of("endpoints_v2", 0, "spans_v2", 0), 1);
        } else {
            assertEquals(List.of(new Day("endpoints", day(TODAY), State.STARTED, 0)), saved.find());
        }
        moveOver(saved, 1, null).run(() -> false);
        assertRows(ONE_DAY, 1);
    }

    @Test
    void theRetentionWindowIsWorkedOutForEveryPass() {
        Clock now = Clock.fixed(Instant.parse("2026-09-19T23:00:00Z"), ZoneOffset.UTC);
        LocalDate asked = LocalDate.of(2026, 6, 21);
        assertEquals(LocalDate.of(2026, 8, 20), MoveOverWorker.oldest(asked, 30, now));
        assertEquals(LocalDate.of(2026, 8, 20), MoveOverWorker.oldest(null, 30, now));
        assertEquals(asked, MoveOverWorker.oldest(asked, 0, now));
        assertEquals(LocalDate.of(2026, 9, 17), MoveOverWorker.oldest(LocalDate.of(2026, 9, 17), 30, now));
    }

    @Test
    void workers() {
        Map.of("", 1, "0", 1, "-1", 1, "invalid", 1, "1", 1, " 4 ", 4, "16", 16, "100", 16)
                .forEach((value, want) -> assertEquals(want, MoveOverWorker.workers(value), value));
    }
}
