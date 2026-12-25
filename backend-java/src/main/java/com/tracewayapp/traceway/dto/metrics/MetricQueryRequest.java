package com.tracewayapp.traceway.dto.metrics;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What a widget asks for.
 *
 * @param intervalMinutes the width of a time bucket, 0 for the one that suits the range
 * @param wholeRange asks for one value per series over the whole range instead of a time series: what a stat, a rating bar
 *     or a breakdown table shows. A percentile of the range cannot be put together from the percentiles of its buckets
 */
public record MetricQueryRequest(@NotEmpty List<@Nullable MetricQueryItem> queries, @NotNull Instant from, @NotNull Instant to,
        int intervalMinutes, boolean wholeRange) {}
