package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.MetricSeriesSet;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.MetricHistogramRepository;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import com.tracewayapp.traceway.util.Uuids;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/**
 * One append-only row per cell per flush, with the dimensions and the buckets as JSON. The build is single-instance, so
 * the in-process aggregator already wrote one row per cell per flush and readers merge the few that are left.
 */
@Repository
@EmbeddedStorage
public class EmbeddedMetricHistogramRepository implements MetricHistogramRepository {
    private static final TableRows<MetricExemplar> METRIC_EXEMPLARS = new TableRows<>("metric_exemplars",
            "project_id, name, recorded_at, dims, value, session_id, target", e -> new Object[] {
                e.projectId(), e.name(), e.recordedAt(), AttributeText.json(e.dims()), e.value(), e.sessionId(), e.target()});

    private static final int MINUTE = 60;
    private static final int HOUR = 3600;
    private static final int MAX_HOT_METRICS = 200;
    /** How much of an hour one DELETE ... RETURNING takes: the returned rows stay in memory until the statement ends. */
    private static final Duration COMPACT_SLICE = Duration.ofMinutes(5);

    private static final String COLUMNS = "project_id, name, recorded_at, grain_seconds, dims, cnt, total, min_val, max_val, "
            + "zero_cnt, buckets, weight_squares";
    private static final TableRows<HistogramCell> CELLS = new TableRows<>("metric_histograms", COLUMNS, cell -> row(cell, MINUTE));
    private static final String INSERT =
            "INSERT INTO metric_histograms (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    /** Rows older than the weight column have no weights, so they are read as sampled at the largest weight. */
    private static final String DELETE_SLICE = "DELETE FROM metric_histograms WHERE project_id = ? AND name = ? AND "
            + "grain_seconds = ? AND recorded_at >= ? AND recorded_at < ? RETURNING dims, cnt, total, min_val, max_val, "
            + "zero_cnt, buckets, CASE WHEN weight_squares > 0 THEN weight_squares ELSE cnt * 1000 END";

    private record Unit(String projectId, String name) {}

    private final JdbcClient jdbc;
    private final Db db;
    private final EmbeddedInserts embeddedInserts;
    private final RowWriter writer;

    EmbeddedMetricHistogramRepository(@Qualifier("telemetry") JdbcClient jdbc, Db db, EmbeddedInserts embeddedInserts, RowWriter writer) {
        this.jdbc = jdbc;
        this.db = db;
        this.embeddedInserts = embeddedInserts;
        this.writer = writer;
    }

    @Override
    public void insertCells(List<HistogramCell> cells) {
        writer.write(CELLS, cells);
    }

    private static Object[] row(HistogramCell cell, int grainSeconds) {
        Histogram h = cell.histogram();
        return new Object[] {cell.projectId(), cell.name(), cell.recordedAt(), grainSeconds, AttributeText.json(cell.dims()),
            h.count(), h.sum(), h.min(), h.max(), h.zero(), h.encodeBuckets(), h.weightSquareSum()};
    }

    @Override
    public void insertExemplars(List<MetricExemplar> exemplars) {
        writer.write(METRIC_EXEMPLARS, exemplars);
    }

    @Override
    public List<MetricSeriesSet> hotSeries(Instant from, int minSeries, int limit) {
        // The grain predicate changes nothing in the result; it lets SQLite use the (grain_seconds, recorded_at) index.
        List<Unit> hot = jdbc.sql("""
                        SELECT project_id, name FROM metric_histograms
                        WHERE grain_seconds IN (:minute, :hour) AND recorded_at >= :from
                        GROUP BY project_id, name HAVING COUNT(DISTINCT dims) >= :min LIMIT :limit""")
                .param("minute", MINUTE).param("hour", HOUR).param("from", from)
                .param("min", minSeries).param("limit", MAX_HOT_METRICS)
                .query((row, context) -> new Unit(row.getString(1), row.getString(2))).list();
        List<MetricSeriesSet> sets = new ArrayList<>();
        for (Unit unit : hot) {
            UUID projectId = Uuids.parse(unit.projectId());
            if (projectId == null) {
                continue;
            }
            sets.add(new MetricSeriesSet(projectId, unit.name(), jdbc.sql("""
                            SELECT DISTINCT dims FROM metric_histograms
                            WHERE project_id = :project AND name = :name AND recorded_at >= :from LIMIT :limit""")
                    .param("project", unit.projectId()).param("name", unit.name())
                    .param("from", from).param("limit", limit)
                    .query((row, context) -> decodeDims(row.getString(1))).list()));
        }
        return sets;
    }

    static Map<String, String> decodeDims(String json) {
        try {
            Map<String, String> dims = Json.decode(json.getBytes(StandardCharsets.UTF_8), new TypeReference<TreeMap<String, String>>() {});
            return dims == null ? Map.of() : dims;
        } catch (JacksonException e) {
            return Map.of();
        }
    }

    @Override
    public int compact(Instant cutoff) {
        Instant end = cutoff.truncatedTo(ChronoUnit.HOURS);
        int replaced = 0;
        while (!Thread.currentThread().isInterrupted()) {
            int step = compactOldestHour(end);
            if (step == 0) {
                break;
            }
            replaced += step;
        }
        return replaced;
    }

    private int compactOldestHour(Instant cutoff) {
        Instant oldest = jdbc.sql("SELECT MIN(recorded_at) FROM metric_histograms WHERE grain_seconds = :grain AND recorded_at < :cutoff")
                .param("grain", MINUTE).param("cutoff", cutoff)
                .query(Instant.class).optional().orElse(null);
        if (oldest == null) {
            return 0;
        }
        Instant from = oldest.truncatedTo(ChronoUnit.HOURS);
        List<Unit> units = jdbc.sql("""
                        SELECT DISTINCT project_id, name FROM metric_histograms
                        WHERE grain_seconds = :grain AND recorded_at >= :from AND recorded_at < :to""")
                .param("grain", MINUTE).param("from", from)
                .param("to", from.plus(Duration.ofHours(1)))
                .query((row, context) -> new Unit(row.getString(1), row.getString(2))).list();
        int replaced = 0;
        for (Unit unit : units) {
            replaced += compact(unit, from);
        }
        return replaced;
    }

    /**
     * Replaces the minute rows of one metric in one hour, in one transaction. The rows it merges are the rows it deleted, so
     * one that arrives meanwhile is neither lost nor counted twice: it stays a minute row for the next pass.
     */
    private int compact(Unit unit, Instant from) {
        UUID projectId = Uuids.parse(unit.projectId());
        if (projectId == null) {
            return 0;
        }
        Database telemetry = db.telemetry();
        return telemetry.inTransaction(() -> telemetry.onConnection(connection -> {
            Map<String, Histogram> merged = new TreeMap<>();
            int count = 0;
            Instant to = from.plus(Duration.ofHours(1));
            for (Instant start = from; start.isBefore(to); start = start.plus(COMPACT_SLICE)) {
                count += takeSlice(connection, unit, start, merged);
            }
            try (PreparedStatement insert = connection.prepareStatement(INSERT)) {
                for (Map.Entry<String, Histogram> cell : merged.entrySet()) {
                    embeddedInserts.bind(insert, row(new HistogramCell(projectId, unit.name(), from, decodeDims(cell.getKey()),
                            cell.getValue()), HOUR));
                    insert.addBatch();
                }
                insert.executeBatch();
            } catch (SQLException e) {
                throw new TelemetryWriteException(e);
            }
            return count;
        }));
    }

    private int takeSlice(Connection connection, Unit unit, Instant start, Map<String, Histogram> merged) {
        int count = 0;
        try (PreparedStatement delete = connection.prepareStatement(DELETE_SLICE)) {
            embeddedInserts.bind(delete, new Object[] {unit.projectId(), unit.name(), MINUTE, start, start.plus(COMPACT_SLICE)});
            try (ResultSet rows = delete.executeQuery()) {
                while (rows.next()) {
                    merged.computeIfAbsent(rows.getString(1), dims -> new Histogram())
                            .merge(Histogram.restore(rows.getDouble(2), rows.getDouble(3), rows.getDouble(4), rows.getDouble(5),
                                    rows.getDouble(6), rows.getString(7), rows.getDouble(8)));
                    count++;
                }
            }
        } catch (SQLException e) {
            throw new TelemetryWriteException(e);
        } catch (JacksonException e) {
            throw new IllegalStateException("metric_histograms: compacting " + unit.name() + " of project " + unit.projectId(), e);
        }
        return count;
    }
}
