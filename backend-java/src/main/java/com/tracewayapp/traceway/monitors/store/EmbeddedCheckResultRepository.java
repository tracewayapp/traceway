package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.store.RowWriter;
import com.tracewayapp.traceway.telemetry.store.TableRows;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jdbi.v3.core.statement.SqlStatement;

/** The run history in an embedded telemetry database. */
@Singleton
public final class EmbeddedCheckResultRepository implements CheckResultRepository {
    private static final String IN_RANGE = " FROM check_results WHERE project_id = :project_id AND recorded_at >= :from AND recorded_at <= :to";

    private static final TableRows<CheckResult> ROWS = new TableRows<>("check_results", """
            project_id, check_id, run_id, check_type, recorded_at, executed_at, status, latency_ms, status_code, \
            error_message, executed_by, screenshot_key, output_key, tls_days_remaining""", r -> new Object[] {
                r.projectId(), r.checkId(), r.runId(), r.checkType(), r.recordedAt(), r.executedAt(), r.status(), r.latencyMs(),
                r.statusCode(), r.errorMessage(), r.executedBy(), r.screenshotKey(), r.outputKey(), r.tlsDaysRemaining()});

    private final Db db;
    private final RowWriter rowWriter;
    private final EmbeddedDialect dialect;

    @Inject
    public EmbeddedCheckResultRepository(Db db, RowWriter rowWriter, EmbeddedDialect dialect) {
        this.db = db;
        this.rowWriter = rowWriter;
        this.dialect = dialect;
    }

    /** Only SQLite makes a writer wait for another one, and only its statements take a limit. */
    @Override
    public void insert(CheckResult r, Duration limit) {
        if (db.telemetry().dialect() == Dialect.DUCKDB) {
            rowWriter.writeAll(ROWS, List.of(r));
            return;
        }
        db.telemetry().withHandle(h -> h.createUpdate("""
                        INSERT INTO check_results (project_id, check_id, run_id, check_type, recorded_at, executed_at, status, latency_ms,
                            status_code, error_message, executed_by, screenshot_key, output_key, tls_days_remaining)
                        VALUES (:project_id, :check_id, :run_id, :check_type, :recorded_at, :executed_at, :status, :latency_ms,
                            :status_code, :error_message, :executed_by, :screenshot_key, :output_key, :tls_days_remaining)""")
                .setQueryTimeout((int) Math.max(1, limit.toSeconds()))
                .bind("project_id", r.projectId()).bind("check_id", r.checkId()).bind("run_id", r.runId())
                .bind("check_type", r.checkType()).bind("recorded_at", r.recordedAt()).bind("executed_at", r.executedAt())
                .bind("status", r.status()).bind("latency_ms", r.latencyMs()).bind("status_code", r.statusCode())
                .bind("error_message", r.errorMessage()).bind("executed_by", r.executedBy())
                .bind("screenshot_key", r.screenshotKey()).bind("output_key", r.outputKey())
                .bind("tls_days_remaining", r.tlsDaysRemaining())
                .execute());
    }

    private static <S extends SqlStatement<S>> S inRange(S statement, UUID projectId, Instant from, Instant to) {
        return statement.bind("project_id", projectId).bind("from", from).bind("to", to);
    }

    @Override
    public Page findByCheck(UUID projectId, int checkId, Instant from, Instant to, String status, int page, int pageSize) {
        String where = IN_RANGE + " AND check_id = :check_id" + (status.isEmpty() ? "" : " AND status = :status");
        return db.telemetry().withHandle(h -> {
            var count = inRange(h.createQuery("SELECT COUNT(*)" + where), projectId, from, to).bind("check_id", checkId);
            var rows = inRange(h.createQuery("""
                    SELECT run_id, check_type, recorded_at, executed_at, status, latency_ms, status_code, error_message,
                        executed_by, screenshot_key, output_key, tls_days_remaining""" + where
                    + " ORDER BY recorded_at DESC LIMIT :limit OFFSET :offset"), projectId, from, to)
                    .bind("check_id", checkId).bind("limit", pageSize).bind("offset", (long) (page - 1) * pageSize);
            if (!status.isEmpty()) {
                count.bind("status", status);
                rows.bind("status", status);
            }
            return new Page(rows.mapTo(CheckResult.Entry.class).list(), count.mapTo(Long.class).one());
        });
    }

    @Override
    public Map<Integer, CheckResult.Aggregates> aggregatesByProject(UUID projectId, Instant from, Instant to) {
        Map<Integer, CheckResult.Aggregates> out = new HashMap<>();
        db.telemetry().withHandle(h -> inRange(h.createQuery("""
                SELECT check_id, COUNT(*) AS total,
                    SUM(CASE WHEN status = 'up' THEN 1 ELSE 0 END) AS up,
                    SUM(CASE WHEN status = 'down' THEN 1 ELSE 0 END) AS down,
                    SUM(CASE WHEN status = 'missed' THEN 1 ELSE 0 END) AS missed,
                    COALESCE(AVG(CASE WHEN status <> 'missed' THEN latency_ms END), 0) AS avg_latency_ms""" + IN_RANGE
                + " GROUP BY check_id"), projectId, from, to)
                .map((rs, ctx) -> out.put(rs.getInt("check_id"), new CheckResult.Aggregates(rs.getLong("total"), rs.getLong("up"),
                        rs.getLong("down"), rs.getLong("missed"), rs.getDouble("avg_latency_ms")))).list());
        return out;
    }

    @Override
    public List<CheckResult.SeriesPoint> seriesByCheck(UUID projectId, int checkId, Instant from, Instant to, int intervalMinutes) {
        return db.telemetry().withHandle(h -> inRange(h.createQuery("SELECT "
                + dialect.bucket("recorded_at", intervalMinutes * 60L) + """
                \sAS bucket, COUNT(*) AS total,
                    SUM(CASE WHEN status = 'up' THEN 1 ELSE 0 END) AS up,
                    SUM(CASE WHEN status = 'missed' THEN 1 ELSE 0 END) AS missed,
                    COALESCE(AVG(CASE WHEN status <> 'missed' THEN latency_ms END), 0) AS avg_latency_ms,
                    COALESCE(MAX(CASE WHEN status <> 'missed' THEN latency_ms END), 0) AS max_latency_ms""" + IN_RANGE
                + " AND check_id = :check_id GROUP BY bucket ORDER BY bucket ASC"), projectId, from, to)
                .bind("check_id", checkId)
                .map((rs, ctx) -> new CheckResult.SeriesPoint(Instant.ofEpochSecond(rs.getLong("bucket")), rs.getLong("total"),
                        rs.getLong("up"), rs.getLong("missed"), rs.getDouble("avg_latency_ms"), rs.getDouble("max_latency_ms")))
                .list());
    }
}
