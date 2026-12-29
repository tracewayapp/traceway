package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.ClickHouseSchema;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.TaskRepository;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Holds what the inserts declare to the migrated schema, and the order of tags to one row per series. */
@EnabledIfEnvironmentVariable(named = "TEST_CLICKHOUSE_URL", matches = ".+")
class ClickHouseInsertsLiveTest {
    private static final List<Class<?>> WRITERS = List.of(
            ClickHouseAiTraceRepository.class,
            ClickHouseEndpointRepository.class,
            ClickHouseExceptionRepository.class,
            ClickHouseLogRecordRepository.class,
            ClickHouseMetricHistogramRepository.class,
            ClickHouseMetricPointRepository.class,
            ClickHouseProfileRepository.class,
            ClickHouseSessionReasonRepository.class,
            ClickHouseSessionRecordingRepository.class,
            ClickHouseSessionRepository.class,
            ClickHouseSpanRepository.class,
            ClickHouseTaskRepository.class,
            ClickHouseEndpointReads.class,
            ClickHouseExceptionReads.class,
            ClickHouseFiredNotificationRepository.class,
            ClickHouseCheckResultRepository.class,
            ClickHouseSloBucketRepository.class);
    /** Their rows carry times the server chose, a few at a time. */
    private static final Set<String> SERVER_TIMES = Set.of("check_results", "fired_notifications", "slo_buckets");
    private static final List<String> KEYS = List.of("server_name", "host.name", "device", "direction", "os.type", "Zone", "état");
    private static ClickHouseSchema schema;
    private static Parts parts;

    @BeforeAll
    static void open() throws IOException {
        schema = new ClickHouseSchema();
        parts = schema.parts;
    }

    @AfterAll
    static void close() throws IOException {
        schema.close();
    }

    private static List<InsertStatement> inserts() throws ReflectiveOperationException {
        List<InsertStatement> inserts = new ArrayList<>();
        for (Class<?> writer : WRITERS) {
            for (Field field : writer.getDeclaredFields()) {
                if (field.getType() == InsertStatement.class && Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    inserts.add((InsertStatement) field.get(null));
                }
            }
        }
        return inserts;
    }

    @Test
    void insertsNameTheColumnsAndThePartitionsOfTheirTables() throws ReflectiveOperationException {
        List<InsertStatement> inserts = inserts();
        assertTrue(inserts.size() >= WRITERS.size(), "every writer declares its inserts");
        for (InsertStatement insert : inserts) {
            Set<String> columns = new HashSet<>(parts.get(ClickHouseSql.class).list(Sql.of(
                    "SELECT name FROM system.columns WHERE database = currentDatabase() AND table = ?", insert.table()),
                    row -> row.text("name")));
            for (String column : insert.columns()) {
                assertTrue(columns.contains(column), insert.table() + " has no column " + column);
            }
            String key = parts.get(ClickHouseSql.class).first(Sql.of("SELECT partition_key FROM system.tables WHERE database = currentDatabase()"
                    + " AND name = ?", insert.table()), row -> row.text("partition_key"));
            String declared = insert.partition() == null ? ""
                    : (insert.partition().monthly() ? "toYYYYMM(" : "toYYYYMMDD(") + insert.partition().column() + ")";
            if (insert.table().equals("log_records")) {
                // Partitioned by a Date column the insert leaves to its default.
                key = parts.get(ClickHouseSql.class).first(Sql.of("SELECT default_expression FROM system.columns WHERE database = currentDatabase()"
                        + " AND table = ? AND name = ?", insert.table(), key), row -> row.text("default_expression"));
                declared = "toDate(" + insert.partition().column() + ")";
            }
            // A column the insert leaves to its default holds the server's time, so all of its rows share a partition.
            boolean clientTimes = !SERVER_TIMES.contains(insert.table()) && insert.columns().stream().anyMatch(key::contains);
            if (insert.partition() != null || clientTimes) {
                assertEquals(key, declared, insert.table());
            }
        }
    }

    private static long indexBytes(String table) {
        return parts.get(ClickHouseSql.class).number(Sql.of("SELECT sum(secondary_indices_uncompressed_bytes) FROM system.parts"
                + " WHERE active AND database = currentDatabase() AND table = ?", table));
    }

    @Test
    void theSkipIndexesOfNewRowsAreLeftToMerges() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        parts.get(TaskRepository.class).insert(List.of(new Task(UUID.randomUUID(), UUID.randomUUID(), "settle", 1, now, "",
                Map.of(), "", "", "%032x".formatted(1), "%016x".formatted(1), "", true)));
        assertEquals(0, indexBytes("tasks_v2"));
        parts.get(ClickHouseSql.class).execute(Sql.of("OPTIMIZE TABLE tasks_v2 FINAL"));
        assertTrue(indexBytes("tasks_v2") > 0);
    }

    private static void assertOneRowPerSeries(String table, UUID projectId, int series) {
        assertEquals(series, parts.get(ClickHouseSql.class).number(Sql.of("SELECT count() AS stored FROM (SELECT tags FROM " + table
                + " WHERE project_id = ? GROUP BY name, recorded_at, tags)", projectId)), table);
    }

    @Test
    void aSeriesIsOneRollupRowWhateverTheOrderOfItsTags() throws IOException {
        UUID projectId = UUID.randomUUID();
        Instant hour = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(1));
        var points = parts.get(MetricPointRepository.class);
        IntStream.range(0, 30).forEach(i -> {
            List<String> keys = new ArrayList<>(KEYS);
            Collections.rotate(keys, i);
            Map<String, String> tags = new LinkedHashMap<>();
            keys.forEach(key -> tags.put(key, "of " + key));
            points.insert(List.of(new MetricPoint(projectId, "system.network.io", i, tags, hour.plusSeconds(i))));
        });
        assertEquals(0, parts.get(ClickHouseSql.class).number(Sql.of("SELECT countIf(tags != mapSort(tags)) AS unsorted FROM metric_points"
                + " WHERE project_id = ?", projectId)));
        for (String table : List.of("metric_points_1m", "metric_points_1h", "metric_points_1d")) {
            assertOneRowPerSeries(table, projectId, 1);
        }
    }

    /** Each of the uploads has its own series and as many points as its number says. */
    @Test
    void uploadsAtTheSameTimeKeepTheirRows() throws Exception {
        UUID projectId = UUID.randomUUID();
        Instant hour = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(1));
        var points = parts.get(MetricPointRepository.class);
        List<Future<?>> uploads = new ArrayList<>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 1; i <= 300; i++) {
                String number = Integer.toString(i);
                List<MetricPoint> upload = IntStream.rangeClosed(1, i).mapToObj(point -> new MetricPoint(projectId, "m" + number,
                        point, point % 7 == 0 ? Map.of() : Map.of("upload", number, "point" + point, "é"),
                        hour.plusSeconds(point))).toList();
                uploads.add(threads.submit(() -> points.insert(upload)));
            }
        }
        for (Future<?> upload : uploads) {
            upload.get();
        }
        ClickHouseSql sql = parts.get(ClickHouseSql.class);
        assertEquals(300, sql.number(Sql.of("SELECT count() FROM (SELECT name, toUInt32(substring(name, 2)) AS i FROM metric_points"
                + " WHERE project_id = ? GROUP BY name HAVING count() = i AND sum(value) = i * (i + 1) / 2 AND countIf(tags ="
                + " if(value % 7 = 0, map(), mapSort(map('upload', toString(i), concat('point', toString(value)), 'é')))) = i)",
                projectId)));
        assertEquals(300 * 301 / 2, sql.number(Sql.of("SELECT countMerge(count_val) FROM metric_points_1h WHERE project_id = ?",
                projectId)));
    }

    /** A writer that does not sort, such as an older instance during a rolling deploy, must not split the rollups either. */
    @Test
    void theRollupViewsSortTags() {
        UUID projectId = UUID.randomUUID();
        for (int i = 0; i < KEYS.size(); i++) {
            List<String> keys = new ArrayList<>(KEYS);
            Collections.rotate(keys, i);
            parts.get(ClickHouseSql.class).execute(Sql.of("INSERT INTO metric_points (project_id, name, value, tags, recorded_at)"
                    + " SELECT toUUID(?), 'system.network.io', 1, mapFromArrays(?, ?), toStartOfHour(now())",
                    projectId, keys, keys.stream().map(key -> "of " + key).toList()));
        }
        for (String table : List.of("metric_points_1m", "metric_points_1h", "metric_points_1d")) {
            assertOneRowPerSeries(table, projectId, 1);
        }
    }
}
