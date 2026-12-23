package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Asks which series, label names or label values exist in a range.
 *
 * @param selectors series matching any of them are returned; none means every series
 */
public record MetricLookup(UUID projectId, List<List<Matcher>> selectors, Instant start, Instant end, Interruption interruption) {
    /** Sorted values without duplicates, and warnings such as an answer cut short. */
    public record Answer<T>(List<T> values, List<String> warnings) {}
}
