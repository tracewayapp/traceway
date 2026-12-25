package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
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
@EmbeddedStorage
public class EmbeddedSliReads implements SliReads {
    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;
    private final EmbeddedSpanReads spans;

    public EmbeddedSliReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect, EmbeddedSpanReads spans) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
        this.spans = spans;
    }

    /** The rows of a query with the columns {@code bucket}, {@code total} and {@code good}. */
    public List<SliBucket> read(Sql query, Instant from, Instant to) {
        return embeddedSql.list(query, row -> {
            Instant start = Instant.ofEpochSecond(row.number("bucket"));
            return start.isBefore(to)
                    ? new SliBucket(start.isBefore(from) ? from : start, row.number("good"), row.number("total")) : null;
        });
    }

    /** A retried export stores a row again under the same id, so ids are counted. */
    private Sql countIds(String timeColumn, int bucketMinutes, Sql good) {
        return Sql.of("SELECT " + dialect.bucket(timeColumn, bucketMinutes * 60L) + " AS bucket, COUNT(DISTINCT id) AS total,"
                + " COUNT(DISTINCT CASE WHEN ").add(good).add(" THEN id END) AS good FROM ");
    }

    private List<SliBucket> read(Sql query, Window window) {
        return read(query.add(" GROUP BY bucket ORDER BY bucket ASC"), window.from(), window.to());
    }

    private static Sql fastEnough(long maxDuration) {
        return Sql.of("duration <= ?", maxDuration);
    }

    @Override
    public List<SliBucket> endpoints(Window window, String endpoint, Long maxDuration, int bucketMinutes) {
        Sql good = maxDuration == null ? Sql.of("status_code < 500") : fastEnough(maxDuration);
        return read(countIds("recorded_at", bucketMinutes, good).add("endpoints_v2 WHERE ").add(Sql.within(window))
                .addIf(maxDuration != null, " AND is_stream = 0").addIf(!endpoint.isEmpty(), " AND endpoint = ?", endpoint), window);
    }

    @Override
    public List<SliBucket> spans(SpanSearch search, Long maxDuration, int bucketMinutes) {
        Sql good = maxDuration == null ? Sql.of("status_code != 2") : fastEnough(maxDuration);
        return read(Sql.of("SELECT " + dialect.bucket("recorded_at", bucketMinutes * 60L) + " AS bucket, COUNT(*) AS total, SUM(CASE WHEN ")
                .add(good).add(" THEN 1 ELSE 0 END) AS good FROM ").add(spans.matching(search)),
                new Window(search.projectId(), search.from(), search.to()));
    }

    @Override
    public List<SliBucket> tasks(Window window, String task, int bucketMinutes) {
        Sql good = Sql.of("(trace_id, span_id) NOT IN (SELECT trace_id, span_id FROM exceptions_v2 WHERE trace_type = 'task' AND ")
                .add(Sql.within(later(window, TASK_EXCEPTION_SLACK))).add(")");
        return read(countIds("recorded_at", bucketMinutes, good).add("tasks_v2 WHERE ").add(Sql.within(window))
                .addIf(!task.isEmpty(), " AND task_name = ?", task), window);
    }

    @Override
    public List<SliBucket> sessions(Window window, String appVersion, boolean includeMessages, int bucketMinutes) {
        Sql good = Sql.of("id NOT IN (SELECT session_id FROM exceptions_v2 WHERE session_id IS NOT NULL AND session_id != '' AND ")
                .add(Sql.within(later(window, SESSION_EXCEPTION_SLACK))).addIf(!includeMessages, " AND is_message = 0").add(")");
        return read(countIds("started_at", bucketMinutes, good)
                .add("sessions WHERE project_id = ? AND started_at >= ? AND started_at <= ?", window.projectId(), window.from(),
                        window.to())
                .addIf(!appVersion.isEmpty(), " AND app_version = ?", appVersion), window);
    }

    private static Window later(Window window, Duration slack) {
        return new Window(window.projectId(), window.from(), window.to().plus(slack));
    }
}
