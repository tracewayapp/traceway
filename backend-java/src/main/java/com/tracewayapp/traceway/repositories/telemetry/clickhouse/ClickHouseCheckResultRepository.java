package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** The run history in ClickHouse, which drops it after 90 days. */
@Repository
@ClickHouseStorage
public class ClickHouseCheckResultRepository implements CheckResultRepository {
    private static final InsertStatement INSERT = InsertStatement.of("check_results", """
            project_id, check_id, run_id, check_type, recorded_at, executed_at, status, latency_ms, status_code, error_message, \
            executed_by, screenshot_key, output_key, tls_days_remaining""", null);
    /** An average over no rows is NaN, which JSON cannot hold, unless it is asked to be NULL. */
    private static final String AVERAGE_LATENCY = "coalesce(avgOrNullIf(latency_ms, status != 'missed'), 0) AS avg_latency";

    private final ClickHouseSql clickHouseSql;

    ClickHouseCheckResultRepository(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    @Override
    public void insert(CheckResult result, Duration limit) {
        ReadDeadline.within(limit, () -> {
            clickHouseSql.insert(INSERT, List.of(result), r -> new Object[] {
                r.projectId(), r.checkId(), r.runId(), r.checkType(), r.recordedAt(), r.executedAt(), r.status(), r.latencyMs(),
                r.statusCode(), r.errorMessage(), r.executedBy(), r.screenshotKey(), r.outputKey(), r.tlsDaysRemaining(),
            });
            return null;
        });
    }

    private static Sql inRange(UUID projectId, Instant from, Instant to) {
        return Sql.of(" FROM check_results WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?", projectId, from, to);
    }

    @Override
    public Page findByCheck(UUID projectId, int checkId, Instant from, Instant to, String status, int limit, long offset) {
        Sql where = inRange(projectId, from, to).add(" AND check_id = ?", checkId)
                .addIf(!status.isEmpty(), " AND status = ?", status);
        long total = clickHouseSql.number(Sql.of("SELECT count()").add(where));
        return new Page(clickHouseSql.list(Sql.of("""
                SELECT run_id, check_type, recorded_at, executed_at, status, latency_ms, status_code, error_message, executed_by,
                    screenshot_key, output_key, tls_days_remaining""").add(where)
                .add(" ORDER BY recorded_at DESC LIMIT ? OFFSET ?", limit, offset),
                row -> new CheckResult.Entry(row.integer("run_id"), row.text("check_type"), row.time("recorded_at"),
                        row.time("executed_at"), row.text("status"), row.decimal("latency_ms"), row.integer("status_code"),
                        row.text("error_message"), row.text("executed_by"), row.text("screenshot_key"), row.text("output_key"),
                        row.integer("tls_days_remaining"))), total);
    }

    @Override
    public Map<Integer, CheckResult.Aggregates> aggregatesByProject(UUID projectId, Instant from, Instant to) {
        Map<Integer, CheckResult.Aggregates> aggregates = new HashMap<>();
        clickHouseSql.list(Sql.of("SELECT check_id, count() AS total, countIf(status = 'up') AS up,"
                + " countIf(status = 'down') AS down, countIf(status = 'missed') AS missed, " + AVERAGE_LATENCY)
                .add(inRange(projectId, from, to)).add(" GROUP BY check_id"), row -> aggregates.put(
                        row.integer("check_id"), new CheckResult.Aggregates(row.number("total"), row.number("up"),
                                row.number("down"), row.number("missed"), row.decimal("avg_latency"))));
        return aggregates;
    }

    @Override
    public List<CheckResult.SeriesPoint> seriesByCheck(UUID projectId, int checkId, Instant from, Instant to,
            int intervalMinutes) {
        return clickHouseSql.list(Sql.of("SELECT toStartOfInterval(recorded_at, INTERVAL ? minute) AS bucket, count() AS total,"
                + " countIf(status = 'up') AS up, countIf(status = 'missed') AS missed, " + AVERAGE_LATENCY
                + ", coalesce(maxOrNullIf(latency_ms, status != 'missed'), 0) AS max_latency", intervalMinutes)
                .add(inRange(projectId, from, to)).add(" AND check_id = ? GROUP BY bucket ORDER BY bucket ASC", checkId),
                row -> new CheckResult.SeriesPoint(row.time("bucket"), row.number("total"), row.number("up"),
                        row.number("missed"), row.decimal("avg_latency"), row.decimal("max_latency")));
    }
}
