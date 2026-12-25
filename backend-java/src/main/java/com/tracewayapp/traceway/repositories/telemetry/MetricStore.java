package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promquery.HistogramGroups;
import com.tracewayapp.traceway.query.promquery.HistogramMetric;
import com.tracewayapp.traceway.query.promquery.HistogramRead;
import com.tracewayapp.traceway.query.promquery.PointRead;
import com.tracewayapp.traceway.query.promquery.PointSeries;
import com.tracewayapp.traceway.query.promquery.Resolution;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The telemetry a PromQL query reads: point metrics (gauges and counters) and distribution metrics (histograms). A failed
 * read throws {@link com.tracewayapp.traceway.repositories.telemetry.sql.StoreException}.
 */
public interface MetricStore {
    /** The point metrics with a sample in the range, sorted. */
    List<String> pointMetrics(UUID projectId, Instant from, Instant to, Interruption interruption);

    List<PointSeries> points(UUID projectId, PointRead read, Interruption interruption);

    /** The finest resolution that still holds samples this old, or the wanted one when that is coarser. */
    Resolution resolution(Instant oldest, Resolution wanted);

    /** The distribution metrics with a row in the range, sorted by name. */
    List<HistogramMetric> histogramMetrics(UUID projectId, Instant from, Instant to, Interruption interruption);

    HistogramGroups histograms(UUID projectId, HistogramRead read, Interruption interruption);
}
