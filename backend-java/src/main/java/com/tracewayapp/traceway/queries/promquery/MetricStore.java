package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The telemetry a PromQL query reads: point metrics (gauges and counters) and distribution metrics (histograms). A failed
 * read throws {@link com.tracewayapp.traceway.queries.sql.StoreException}.
 */
public interface MetricStore {
    static MetricStore get() {
        return Repositories.get(MetricStore.class);
    }

    /** The point metrics with a sample in the range, sorted. */
    List<String> pointMetrics(UUID projectId, Instant from, Instant to, Interruption interruption);

    List<PointSeries> points(UUID projectId, PointRead read, Interruption interruption);

    /** The finest resolution that still holds samples this old, or the wanted one when that is coarser. */
    Resolution resolution(Instant oldest, Resolution wanted);

    /** The distribution metrics with a row in the range, sorted by name. */
    List<HistogramMetric> histogramMetrics(UUID projectId, Instant from, Instant to, Interruption interruption);

    HistogramGroups histograms(UUID projectId, HistogramRead read, Interruption interruption);
}
