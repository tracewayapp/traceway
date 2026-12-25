package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

/** The run history in an embedded telemetry database. */
@Repository
@EmbeddedStorage
public class EmbeddedCheckResultRepository implements CheckResultRepository {
    private static final String IN_RANGE = " FROM check_results WHERE project_id = :project_id "
            + "AND recorded_at >= :from AND recorded_at <= :to";

    private static final TableRows<CheckResult> ROWS = new TableRows<>("check_results", """
            project_id, check_id, run_id, check_type, recorded_at, executed_at, status, latency_ms, status_code, \
            error_message, executed_by, screenshot_key, output_key, tls_days_remaining""", r -> new Object[] {
                r.projectId(), r.checkId(), r.runId(), r.checkType(), r.recordedAt(), r.executedAt(), r.status(),
                r.latencyMs(), r.statusCode(), r.errorMessage(), r.executedBy(), r.screenshotKey(), r.outputKey(),
                r.tlsDaysRemaining()});

    private final JdbcClient jdbc;
    private final Db db;
    private final RowWriter rowWriter;
    private final EmbeddedDialect dialect;

    public EmbeddedCheckResultRepository(@Qualifier("telemetry") JdbcClient jdbc, Db db, RowWriter rowWriter,
            EmbeddedDialect dialect) {
        this.jdbc = jdbc;
        this.db = db;
        this.rowWriter = rowWriter;
        this.dialect = dialect;
    }

    /** Only SQLite makes a writer wait for another one, and only its statements take a limit. */
    @Override
    public void insert(CheckResult result, Duration limit) {
        if (db.telemetry().dialect() == Dialect.DUCKDB) {
            rowWriter.writeAll(ROWS, List.of(result));
            return;
        }
        jdbc.sql("""
                        INSERT INTO check_results (project_id, check_id, run_id, check_type, recorded_at, executed_at, status,
                            latency_ms, status_code, error_message, executed_by, screenshot_key, output_key, tls_days_remaining)
                        VALUES (:project_id, :check_id, :run_id, :check_type, :recorded_at, :executed_at, :status, :latency_ms,
                            :status_code, :error_message, :executed_by, :screenshot_key, :output_key, :tls_days_remaining)""")
                .withQueryTimeout((int) Math.max(1, limit.toSeconds()))
                .param("project_id", result.projectId()).param("check_id", result.checkId()).param("run_id", result.runId())
                .param("check_type", result.checkType()).param("recorded_at", result.recordedAt())
                .param("executed_at", result.executedAt()).param("status", result.status())
                .param("latency_ms", result.latencyMs()).param("status_code", result.statusCode())
                .param("error_message", result.errorMessage()).param("executed_by", result.executedBy())
                .param("screenshot_key", result.screenshotKey()).param("output_key", result.outputKey())
                .param("tls_days_remaining", result.tlsDaysRemaining())
                .update();
    }

    private static StatementSpec inRange(StatementSpec statement, UUID projectId, Instant from, Instant to) {
        return statement.param("project_id", projectId).param("from", from).param("to", to);
    }

    @Override
    public Page findByCheck(UUID projectId, int checkId, Instant from, Instant to, String status, int limit, long offset) {
        String where = IN_RANGE + " AND check_id = :check_id" + (status.isEmpty() ? "" : " AND status = :status");
        var count = inRange(jdbc.sql("SELECT COUNT(*)" + where), projectId, from, to).param("check_id", checkId);
        var rows = inRange(jdbc.sql("""
                SELECT run_id, check_type, recorded_at, executed_at, status, latency_ms, status_code, error_message,
                    executed_by, screenshot_key, output_key, tls_days_remaining""" + where
                + " ORDER BY recorded_at DESC LIMIT :limit OFFSET :offset"), projectId, from, to)
                .param("check_id", checkId).param("limit", limit).param("offset", offset);
        if (!status.isEmpty()) {
            count.param("status", status);
            rows.param("status", status);
        }
        return new Page(rows.query(CheckResult.Entry.class).list(), count.query(Long.class).single());
    }

    @Override
    public Map<Integer, CheckResult.Aggregates> aggregatesByProject(UUID projectId, Instant from, Instant to) {
        Map<Integer, CheckResult.Aggregates> out = new HashMap<>();
        inRange(jdbc.sql("""
                SELECT check_id, COUNT(*) AS total,
                    SUM(CASE WHEN status = 'up' THEN 1 ELSE 0 END) AS up,
                    SUM(CASE WHEN status = 'down' THEN 1 ELSE 0 END) AS down,
                    SUM(CASE WHEN status = 'missed' THEN 1 ELSE 0 END) AS missed,
                    COALESCE(AVG(CASE WHEN status <> 'missed' THEN latency_ms END), 0) AS avg_latency_ms""" + IN_RANGE
                + " GROUP BY check_id"), projectId, from, to)
                .query((rs, ctx) -> out.put(rs.getInt("check_id"), new CheckResult.Aggregates(rs.getLong("total"),
                        rs.getLong("up"), rs.getLong("down"), rs.getLong("missed"), rs.getDouble("avg_latency_ms")))).list();
        return out;
    }

    @Override
    public List<CheckResult.SeriesPoint> seriesByCheck(UUID projectId, int checkId, Instant from, Instant to,
            int intervalMinutes) {
        return inRange(jdbc.sql("SELECT "
                + dialect.bucket("recorded_at", intervalMinutes * 60L) + """
                \sAS bucket, COUNT(*) AS total,
                    SUM(CASE WHEN status = 'up' THEN 1 ELSE 0 END) AS up,
                    SUM(CASE WHEN status = 'missed' THEN 1 ELSE 0 END) AS missed,
                    COALESCE(AVG(CASE WHEN status <> 'missed' THEN latency_ms END), 0) AS avg_latency_ms,
                    COALESCE(MAX(CASE WHEN status <> 'missed' THEN latency_ms END), 0) AS max_latency_ms""" + IN_RANGE
                + " AND check_id = :check_id GROUP BY bucket ORDER BY bucket ASC"), projectId, from, to)
                .param("check_id", checkId)
                .query((rs, ctx) -> new CheckResult.SeriesPoint(Instant.ofEpochSecond(rs.getLong("bucket")), rs.getLong("total"),
                        rs.getLong("up"), rs.getLong("missed"), rs.getDouble("avg_latency_ms"), rs.getDouble("max_latency_ms")))
                .list();
    }
}
