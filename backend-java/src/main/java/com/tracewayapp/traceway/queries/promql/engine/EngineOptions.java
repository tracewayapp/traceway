package com.tracewayapp.traceway.queries.promql.engine;

import java.util.function.LongUnaryOperator;

/**
 * How queries run. The last three are experimental features of Prometheus that Traceway leaves off; its own tests need
 * them.
 *
 * @param maxSamples how many samples a query may hold at once
 * @param defaultSubqueryStep the step in milliseconds of a subquery that names none, from its range
 * @param delayedNameRemoval drops metric names at the end of the query, not in each function
 */
public record EngineOptions(
    int maxSamples, LongUnaryOperator defaultSubqueryStep,
    boolean delayedNameRemoval, boolean typeAndUnitLabels, boolean startTimestamps
) {
    public EngineOptions(int maxSamples, LongUnaryOperator defaultSubqueryStep) {
        this(maxSamples, defaultSubqueryStep, false, false, false);
    }
}
