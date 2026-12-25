package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.query.logql.LogCondition;
import com.tracewayapp.traceway.query.logql.LogCount;
import com.tracewayapp.traceway.query.logql.LogField;
import com.tracewayapp.traceway.query.logql.LogFilter;
import com.tracewayapp.traceway.query.logql.LogFixture;
import com.tracewayapp.traceway.query.logql.LogSelect;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The cases of Go's log_logql_test.go. */
@OnEmbeddedStores
class EmbeddedLogStoreTest {
    private static final Instant BASE = LogFixture.T0;
    private static final LogField REGION = LogField.of("region");

    @TempDir
    Path directory;
    private final Storage storage;
    private LogFixture logs;

    EmbeddedLogStoreTest(Storage storage) {
        this.storage = storage;
    }

    @AfterEach
    void close() {
        logs.close();
    }

    @BeforeEach
    void insert() {
        logs = new LogFixture(directory, storage);
        logs.insert(logs.project, List.of(
            LogFixture.line(BASE, "api", "INFO", "GET /a ok", Map.of("region", "eu"), Map.of()),
            LogFixture.line(BASE.plusMillis(1500), "api", "ERROR", "GET /b failed", Map.of("region", "eu"), Map.of("region", "ignored")),
            LogFixture.line(BASE.plusSeconds(2), "web", "WARN", "slow", Map.of(), Map.of("region", "us")),
            LogFixture.line(BASE.plusSeconds(2).plusNanos(1000), "", "", "no service", Map.of("region", ""), Map.of("region", "ap")),
            LogFixture.line(BASE.plusSeconds(3), "web", "DEBUG", "über ok", Map.of(), Map.of())));
        logs.insert(UUID.randomUUID(), List.of(
            LogFixture.line(BASE.plusSeconds(1), "api", "INFO", "other project", Map.of(), Map.of())));
    }

    private LogFilter filter(LogCondition... conditions) {
        return between(BASE.minusSeconds(1), BASE.plusSeconds(60), conditions);
    }

    private LogFilter between(Instant after, Instant until, LogCondition... conditions) {
        return new LogFilter(logs.project, after, until, List.of(conditions), List.of(), List.of(), List.of());
    }

    private static LogCondition is(LogField field, String... values) {
        return new LogCondition(field, List.of(values), false);
    }

    private static LogCondition not(LogField field, String... values) {
        return new LogCondition(field, List.of(values), true);
    }

    private String bodies(LogFilter filter) {
        return bodies(new LogSelect(filter, LogSelect.Order.OLDEST_FIRST, 0));
    }

    private String bodies(LogSelect select) {
        List<String> bodies = new ArrayList<>();
        logs.store.stream(select, Interruption.after(Duration.ofSeconds(10)), line -> bodies.add(line.body()));
        return String.join("|", bodies);
    }

    @Test
    void ordersAndLimits() {
        assertEquals("über ok|no service", bodies(new LogSelect(filter(), LogSelect.Order.NEWEST_FIRST, 2)));
        assertEquals("GET /a ok|GET /b failed|slow|no service|über ok", bodies(filter()));
    }

    @Test
    void theRangeIsOpenAtItsStart() {
        Instant second = BASE.plusSeconds(2);
        assertEquals("GET /b failed", bodies(between(BASE.plusMillis(1500).minusNanos(1), second.minusNanos(1))));
        assertEquals("GET /b failed|slow", bodies(between(BASE, second)));
    }

    @Test
    void conditions() {
        assertEquals("slow|über ok", bodies(filter(is(LogField.SERVICE, "web"))));
        assertEquals("no service", bodies(filter(is(LogField.SERVICE, "unknown_service"))));
        assertEquals("", bodies(filter(is(LogField.SERVICE, ""))));
        assertEquals("slow|über ok", bodies(filter(not(LogField.SERVICE, "api", "unknown_service"))));
        assertEquals("GET /b failed|slow", bodies(filter(is(LogField.LEVEL, "error", "warn"))));
        assertEquals("no service", bodies(filter(is(LogField.LEVEL, "unknown"))));
        assertEquals("", bodies(filter(is(LogField.LEVEL))));
        assertEquals("GET /a ok|GET /b failed", bodies(filter(is(REGION, "eu"))));
        assertEquals("slow|no service", bodies(filter(is(REGION, "ap", "us"))));
        assertEquals("über ok", bodies(filter(is(REGION, ""))));
        assertEquals("slow|no service|über ok", bodies(filter(not(REGION, "eu"))));
    }

    @Test
    void lineFiltersMatchCase() {
        assertEquals("über ok", bodies(new LogFilter(logs.project, BASE.minusSeconds(1), BASE.plusSeconds(60), List.of(), List.of(),
            List.of("ok"), List.of("GET", "OK"))));
    }

    private List<LogCount.Row> count(Duration width, long maxLines, List<LogField> fields) {
        LogCount count = new LogCount(filter(), LogFixture.nanos(BASE.minusSeconds(1)), width.toNanos(), fields, maxLines, 1000, 1 << 20);
        return logs.store.count(count, Interruption.after(Duration.ofSeconds(10)));
    }

    @Test
    void theLineLimitAppliesBeforeGrouping() {
        List<LogCount.Row> rows = count(Duration.ofMinutes(1), 3, List.of());
        assertEquals(1, rows.size());
        assertEquals(3, rows.getFirst().lines());
    }

    @Test
    void countsPerBucket() {
        List<String> rows = count(Duration.ofSeconds(1), 1000, List.of(LogField.SERVICE, LogField.LEVEL, REGION)).stream()
            .map(row -> row.bucket() + " " + String.join(",", row.values()) + " " + row.lines() + " " + row.bytes()).sorted().toList();
        assertEquals(List.of("1 api,3,eu 1 9", "3 api,5,eu 1 13", "3 web,4,us 1 4", "4 ,0,ap 1 10", "4 web,2, 1 8"), rows);
    }

    @Test
    void refusesAWideGroup() {
        logs.insert(logs.project, List.of(
            LogFixture.line(BASE.plusSeconds(4), "x".repeat(1024), "INFO", "large service", Map.of(), Map.of())));
        assertThrows(LogCount.TooWideException.class, () -> count(Duration.ofMinutes(1), 10, List.of(LogField.SERVICE)));
    }
}
