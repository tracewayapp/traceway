package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.MetricSeriesSet;
import java.time.Instant;
import java.util.List;

/** metric_histograms and metric_exemplars. */
public interface MetricHistogramRepository {
    void insertCells(List<HistogramCell> cells);

    void insertExemplars(List<MetricExemplar> exemplars);

    /**
     * The series of every metric that has at least {@code minSeries} of them since {@code from}, at most {@code limit} each,
     * so a series budget can count what is stored and not what one process has seen.
     */
    List<MetricSeriesSet> hotSeries(Instant from, int minSeries, int limit);

    /** Folds minute rows older than the cutoff into one row per cell per hour; returns how many it replaced. */
    int compact(Instant cutoff);
}
