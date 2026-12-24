package com.tracewayapp.traceway.queries.logquery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.telemetry.TelemetryDatabase;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The logs of Go's engine_sqlite_test.go in an embedded store. */
final class LogFixture implements AutoCloseable {
    static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");
    static final int LINES = 180;
    private static final ObjectMapper JSON = new ObjectMapper();

    final UUID project = UUID.randomUUID();
    final LogStore store;
    private final TelemetryDatabase databases;
    private final Db db;
    private final Database database;

    LogFixture(Path directory, Storage storage) {
        databases = new TelemetryDatabase(directory, storage);
        db = databases.db;
        database = db.telemetry();
        store = EmbeddedLogStore.of(database);
    }

    @Override
    public void close() {
        databases.close();
    }

    static long nanos(Instant time) {
        return time.getEpochSecond() * 1_000_000_000 + time.getNano();
    }

    static LogLine line(Instant at, String service, String severity, String body, Map<String, String> resource, Map<String, String> attributes) {
        return new LogLine(nanos(at), "", "", severity, 0, service, body, resource, "", Map.of(), attributes);
    }

    void insert(UUID projectId, List<LogLine> lines) {
        database.inTransaction(handle -> {
            var batch = handle.prepareBatch("INSERT INTO log_records (id, project_id, timestamp, trace_id, span_id, severity_text,"
                + " severity_number, service_name, body, resource_attributes, scope_name, scope_attributes, log_attributes)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
            for (LogLine line : lines) {
                Instant at = Instant.ofEpochSecond(Math.floorDiv(line.nanos(), 1_000_000_000L), Math.floorMod(line.nanos(), 1_000_000_000L));
                Object[] values = {UUID.randomUUID().toString(), projectId.toString(), at, line.traceId(), line.spanId(),
                    line.severityText(), line.severityNumber(), line.serviceName(), line.body(), json(line.resourceAttributes()),
                    line.scopeName(), json(line.scopeAttributes()), json(line.logAttributes())};
                for (int i = 0; i < values.length; i++) {
                    batch.bind(i, values[i]);
                }
                batch.add();
            }
            return batch.execute();
        });
    }

    private static String json(Map<String, String> attributes) {
        try {
            return JSON.writeValueAsString(attributes);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Every line is a quarter second past its ten seconds, so that bucket edges are checked below the second. */
    List<LogLine> insertTestLogs() {
        List<LogLine> lines = new ArrayList<>();
        for (int i = 0; i < LINES; i++) {
            Instant at = T0.plusMillis(i * 10_000L + 250);
            boolean failed = i % 6 == 0;
            String route = failed ? "/checkout" : "/home";
            String body = "{\"msg\":\"%s\",\"status\":%d,\"latency\":\"%dms\",\"route\":\"%s\"}".formatted(
                failed ? "request failed with error" : "ok", failed ? 500 : 200, 10 * (i % 10) + 10, route);
            lines.add(new LogLine(nanos(at), "%032x".formatted(i), "%016x".formatted(i), failed ? "ERROR" : "INFO", failed ? 17 : 9, "api",
                body, Map.of("service.name", "api", "host.name", "h1", "region", "eu"), "api.handler", Map.of(),
                Map.of("http.route", route, "user.id", Integer.toString(i % 3))));
            if (i % 2 == 0) {
                lines.add(new LogLine(nanos(at.plusSeconds(1)), "", "", "WARNING", 13, "web",
                    "level=warn msg=\"slow page\" took=%dms size=%dKB \u001b[31mred\u001b[0m".formatted(100 * (i % 4 + 1), i % 5 + 1),
                    Map.of("service.name", "web", "host.name", "h2", "region", "us"), "", Map.of(), Map.of()));
            }
        }
        lines.add(line(T0.plus(Duration.ofMinutes(5)), "", "", "orphan line", Map.of(), Map.of()));
        insert(project, lines);
        insert(UUID.randomUUID(), lines);
        return lines;
    }
}
