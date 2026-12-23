package com.tracewayapp.traceway.clientmetrics;

import com.tracewayapp.traceway.telemetry.model.MetricSeriesSet;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * How a {@link ClientMetricsPipeline} runs. {@link #defaults()} is a pipeline of its own: caps per process, no shared state.
 *
 * @param maxCells bounds the cells held between two flushes, and so the memory
 * @param seriesBudget the series one metric may have per project per day
 * @param observationsPerMinute what one address may add to one project per minute
 * @param dedupMegabytes the memory of the filter that recognizes resent payloads, 0 for the default
 * @param instances the backend instances sharing the traffic
 * @param store null when the caps are per process and reset on restart
 * @param hotSeries the stored series of metrics near their budget; null for none
 */
public record PipelineConfig(
        Duration flushInterval,
        int maxCells,
        int seriesBudget,
        int observationsPerMinute,
        int dedupMegabytes,
        IntSupplier instances,
        GuardStore store,
        HotSeries hotSeries,
        Consumer<Exception> onError,
        OnMetrics onMetrics) {
    /** Reads the stored series of metrics that have at least {@code minSeries} of them since {@code from}. */
    public interface HotSeries {
        List<MetricSeriesSet> read(Instant from, int minSeries, int limit);
    }

    /** Is told which metrics a flush wrote. */
    public interface OnMetrics {
        void seen(UUID projectId, List<SeenMetric> metrics);
    }

    public static PipelineConfig defaults() {
        return new PipelineConfig(Duration.ofSeconds(10), 500_000, Guard.DEFAULT_SERIES_BUDGET, 6000, 0, () -> 1, null, null,
                error -> { }, (projectId, metrics) -> { });
    }

    /** Values under 1 keep the default. */
    public PipelineConfig withLimits(int flushSeconds, int cells, int megabytes) {
        return new PipelineConfig(flushSeconds > 0 ? Duration.ofSeconds(flushSeconds) : flushInterval, cells > 0 ? cells : maxCells,
                seriesBudget, observationsPerMinute, megabytes, instances, store, hotSeries, onError, onMetrics);
    }

    public PipelineConfig withCaps(int series, int observations) {
        return new PipelineConfig(flushInterval, maxCells, series, observations, dedupMegabytes, instances, store, hotSeries,
                onError, onMetrics);
    }

    public PipelineConfig sharing(IntSupplier liveInstances, GuardStore guardStore, HotSeries stored) {
        return new PipelineConfig(flushInterval, maxCells, seriesBudget, observationsPerMinute, dedupMegabytes, liveInstances,
                guardStore, stored, onError, onMetrics);
    }

    public PipelineConfig reporting(Consumer<Exception> errors, OnMetrics metrics) {
        return new PipelineConfig(flushInterval, maxCells, seriesBudget, observationsPerMinute, dedupMegabytes, instances, store,
                hotSeries, errors, metrics);
    }
}
