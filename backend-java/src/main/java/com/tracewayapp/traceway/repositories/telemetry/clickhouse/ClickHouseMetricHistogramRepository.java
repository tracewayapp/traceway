package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.MetricSeriesSet;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.repositories.telemetry.HistogramDimensions;
import com.tracewayapp.traceway.repositories.telemetry.MetricHistogramRepository;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/**
 * One row per cell and flush. Rows of the same cell, from another flush or another instance, are merged by the table engine,
 * and materialized views on this insert fill the hourly and daily rollups.
 */
@Repository
@ClickHouseStorage
public class ClickHouseMetricHistogramRepository implements MetricHistogramRepository {
    private static final String DIMENSIONS = String.join(", ", HistogramDimensions.COLUMNS);
    private static final InsertStatement CELLS = InsertStatement.of("metric_histograms", "project_id, name, recorded_at, "
            + DIMENSIONS + ", tags, cnt, total, min_val, max_val, zero_cnt, buckets, weight_squares", Partition.daily("recorded_at"));
    private static final InsertStatement EXEMPLARS = InsertStatement.of("metric_exemplars",
            "project_id, name, recorded_at, dims, value, session_id, target", Partition.monthly("recorded_at"));
    private static final int MAX_HOT_METRICS = 200;

    private final ClickHouseInserts clickHouseInserts;
    private final ClickHouseSql clickHouseSql;

    ClickHouseMetricHistogramRepository(ClickHouseInserts clickHouseInserts, ClickHouseSql clickHouseSql) {
        this.clickHouseInserts = clickHouseInserts;
        this.clickHouseSql = clickHouseSql;
    }

    private record Unit(UUID projectId, String name) {}

    @Override
    public void insertCells(List<HistogramCell> cells) {
        clickHouseInserts.insert(CELLS, cells, ClickHouseMetricHistogramRepository::values);
    }

    private static Object[] values(HistogramCell cell) {
        Map<String, String> dims = cell.dims() == null ? Map.of() : cell.dims();
        Histogram h = cell.histogram();
        List<Object> values = new ArrayList<>(List.of(cell.projectId(), cell.name(), cell.recordedAt()));
        HistogramDimensions.COLUMNS.forEach(column -> values.add(dims.getOrDefault(HistogramDimensions.key(column), "")));
        values.addAll(List.of(HistogramDimensions.tags(dims), h.count(), h.sum(), h.min(), h.max(), h.zero(),
                List.of(List.copyOf(h.buckets().keySet()), h.buckets().values().stream().mapToDouble(Double::doubleValue).toArray()), h.weightSquareSum()));
        return values.toArray();
    }

    @Override
    public void insertExemplars(List<MetricExemplar> exemplars) {
        clickHouseInserts.insert(EXEMPLARS, exemplars, e -> new Object[] {
            e.projectId(), e.name(), e.recordedAt(), e.dims(), e.value(), e.sessionId(), e.target(),
        });
    }

    /**
     * From the hourly rollup: it holds what every instance wrote, and a day of it is a small read. Tags are compared sorted,
     * because rows from before they were written in key order hold one series under several orders.
     */
    @Override
    public List<MetricSeriesSet> hotSeries(Instant from, int minSeries, int limit) {
        Instant hour = from.truncatedTo(ChronoUnit.HOURS);
        List<Unit> hot = clickHouseSql.list(Sql.of("SELECT project_id, name FROM metric_histograms_1h WHERE recorded_at >= ?"
                + " GROUP BY project_id, name HAVING uniq(" + DIMENSIONS + ", mapSort(tags)) >= ? LIMIT " + MAX_HOT_METRICS,
                hour, minSeries), row -> new Unit(row.uuid("project_id"), row.text("name")));
        List<MetricSeriesSet> sets = new ArrayList<>(hot.size());
        for (Unit unit : hot) {
            sets.add(new MetricSeriesSet(unit.projectId(), unit.name(), clickHouseSql.list(Sql.of("SELECT DISTINCT " + DIMENSIONS
                    + ", mapSort(tags) AS sorted FROM metric_histograms_1h WHERE project_id = ? AND name = ? AND recorded_at >= ?"
                    + " LIMIT " + limit, unit.projectId(), unit.name(), hour), row -> {
                        List<String> columns = HistogramDimensions.COLUMNS.stream().map(row::text).toList();
                        return HistogramDimensions.join(columns, row.map("sorted"));
                    })));
        }
        return sets;
    }

    /** The table engine merges the rows of a cell, and long ranges read the rollups. */
    @Override
    public int compact(Instant cutoff) {
        return 0;
    }
}
