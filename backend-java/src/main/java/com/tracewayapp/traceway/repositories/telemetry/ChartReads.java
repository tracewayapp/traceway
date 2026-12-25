package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ChartStats;
import java.util.List;

/** The aggregates a chart of numbers is drawn from: log attributes, span durations and span attributes. */
public interface ChartReads<T> {
    /** One row per bucket of {@code stepSeconds}, or a single one for the whole range when that is 0. */
    List<ChartStats> chartStats(T charted, long stepSeconds);

    List<ChartBinning.Counted> chartBins(T charted, ChartBinning binning);
}
