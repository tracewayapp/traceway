package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.SliReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseSliReads implements SliReads {
    private final ClickHouseSql clickHouseSql;

    ClickHouseSliReads(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    /** The start of the slice a time column falls in, in Unix seconds. */
    public static String slice(String column, int bucketMinutes) {
        return ClickHouseConditions.epochBucket(column, bucketMinutes * 60L);
    }

    /** The rows of a query with the columns {@code bucket}, {@code total} and {@code good}. */
    public List<SliBucket> read(Sql query, Instant from, Instant to) {
        return clickHouseSql.list(query, row -> {
            Instant start = Instant.ofEpochSecond(row.number("bucket"));
            return start.isBefore(to)
                    ? new SliBucket(start.isBefore(from) ? from : start, row.number("good"), row.number("total")) : null;
        });
    }

    /** A retried export stores a row again under the same id, so ids are counted. */
    private static Sql countIds(int bucketMinutes, Sql good) {
        return Sql.of("SELECT " + slice("recorded_at", bucketMinutes) + " AS bucket, uniqExact(id) AS total, uniqExactIf(id, ")
                .add(good).add(") AS good FROM ");
    }

    private List<SliBucket> read(Sql query, Window window) {
        return read(query.add(" GROUP BY bucket ORDER BY bucket ASC"), window.from(), window.to());
    }

    @Override
    public List<SliBucket> endpoints(Window window, String endpoint, Long maxDuration, int bucketMinutes) {
        Sql good = maxDuration == null ? Sql.of("status_code < 500") : Sql.of("duration <= ?", maxDuration);
        return read(countIds(bucketMinutes, good).add("endpoints_v2 WHERE ").add(Sql.within(window))
                .addIf(maxDuration != null, " AND is_stream = 0").addIf(!endpoint.isEmpty(), " AND endpoint = ?", endpoint), window);
    }

    @Override
    public List<SliBucket> spans(SpanSearch search, Long maxDuration, int bucketMinutes) {
        Sql good = maxDuration == null ? Sql.of("status_code != 2") : Sql.of("duration <= ?", maxDuration);
        return read(ClickHouseSpanReads.sliCounts(search, good, bucketMinutes), search.from(), search.to());
    }

    @Override
    public List<SliBucket> tasks(Window window, String task, int bucketMinutes) {
        Sql good = Sql.of("NOT ((trace_id, span_id) IN (SELECT trace_id, span_id FROM exceptions_v2 WHERE trace_type = 'task' AND ")
                .add(Sql.within(later(window, TASK_EXCEPTION_SLACK))).add("))");
        return read(countIds(bucketMinutes, good).add("tasks_v2 WHERE ").add(Sql.within(window))
                .addIf(!task.isEmpty(), " AND task_name = ?", task), window);
    }

    @Override
    public List<SliBucket> sessions(Window window, String appVersion, boolean includeMessages, int bucketMinutes) {
        Sql good = Sql.of("NOT (id IN (SELECT assumeNotNull(session_id) FROM exceptions_v2 WHERE session_id IS NOT NULL AND ")
                .add(Sql.within(later(window, SESSION_EXCEPTION_SLACK))).addIf(!includeMessages, " AND is_message = 0").add("))");
        return read(Sql.of("SELECT " + slice("started_at", bucketMinutes) + " AS bucket, count() AS total, countIf(").add(good)
                .add(") AS good FROM sessions FINAL WHERE project_id = ? AND started_at >= ? AND started_at <= ?",
                        window.projectId(), window.from(), window.to())
                .addIf(!appVersion.isEmpty(), " AND app_version = ?", appVersion), window);
    }

    private static Window later(Window window, Duration slack) {
        return new Window(window.projectId(), window.from(), window.to().plus(slack));
    }
}
