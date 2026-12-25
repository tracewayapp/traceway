package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.query.promql.engine.ExprPath;
import com.tracewayapp.traceway.query.promql.engine.Preprocessor;
import com.tracewayapp.traceway.query.promql.engine.SelectorTimes;
import com.tracewayapp.traceway.query.promql.parser.Expr;
import com.tracewayapp.traceway.query.promql.parser.PromqlParser;
import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.repositories.telemetry.MetricStore;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * The resolution the samples of a query are read at: the coarsest one that is no longer than the step and leaves enough
 * samples in every range selector, then the finest one the store still holds for the oldest sample the query reaches.
 *
 * @param lookback in milliseconds, wide enough for an instant selector to find the last bucket
 * @param notes what the user should know about the choice
 */
record ReadPlan(Resolution resolution, long lookback, List<String> notes) {
    static final long SUBQUERY_STEP = 60_000;

    private static final int SAMPLES_PER_RANGE = 4;
    /**
     * One evaluation of a short range is cheap to read as stored, and is then exactly what Prometheus returns, so an instant
     * query reads buckets only for ranges that still hold this many.
     */
    private static final int SAMPLES_PER_INSTANT_RANGE = 60;

    /** These answer from every sample in their range, so one sample per bucket would change more than their resolution. */
    private static final Set<String> SAMPLE_COUNTING = Set.of("count_over_time", "sum_over_time", "changes", "resets",
        "quantile_over_time", "stddev_over_time", "stdvar_over_time", "mad_over_time", "present_over_time", "absent_over_time");

    private static final List<Resolution> COARSEST_FIRST = List.of(Resolution.DAY, Resolution.HOUR, Resolution.MINUTE);

    /** What decides about the resolution. Durations are in nanoseconds, 0 when there is none. */
    private static final class Needs {
        long shortestRange;
        long shortestStep;
        boolean everySample;

        Needs(Expr expr, long step) {
            shortestStep = step * QueryDuration.MILLISECOND;
            ExprPath.walk(expr, (node, path) -> {
                if (node instanceof Expr.MatrixSelector matrix) {
                    if (shortestRange == 0 || matrix.range < shortestRange) {
                        shortestRange = matrix.range;
                    }
                    everySample |= isCounted(path);
                } else if (node instanceof Expr.Subquery subquery) {
                    long own = subquery.step == 0 ? SUBQUERY_STEP * QueryDuration.MILLISECOND : subquery.step;
                    if (shortestStep == 0 || own < shortestStep) {
                        shortestStep = own;
                    }
                }
            });
        }

        private static boolean isCounted(List<Expr> path) {
            return path.reversed().stream().filter(n -> !(n instanceof Expr.Paren)).findFirst()
                .filter(n -> n instanceof Expr.Call call && SAMPLE_COUNTING.contains(call.function.name())).isPresent();
        }

        Resolution coarsest(int samplesPerRange) {
            if (everySample || shortestStep == 0 && shortestRange == 0) {
                return Resolution.RAW;
            }
            for (Resolution r : COARSEST_FIRST) {
                long nanos = r.seconds() * QueryDuration.SECOND;
                if ((shortestStep == 0 || nanos <= shortestStep) && (shortestRange == 0 || samplesPerRange * nanos <= shortestRange)) {
                    return r;
                }
            }
            return Resolution.RAW;
        }
    }

    /** All times are in milliseconds; a step of 0 is an instant query. */
    static ReadPlan of(MetricStore store, Expr expr, long start, long end, long step, long lookback) {
        Needs needs = new Needs(expr, step);
        Resolution wanted = needs.coarsest(step == 0 ? SAMPLES_PER_INSTANT_RANGE : SAMPLES_PER_RANGE);
        long oldest = span(expr, start, end, step, Math.max(lookback, 2 * wanted.millis())).start();
        Resolution got = store.resolution(Instant.ofEpochMilli(oldest), wanted);
        long twice = 2 * got.seconds() * QueryDuration.SECOND;
        List<String> notes = List.of();
        if (got.compareTo(wanted) > 0) {
            String note = "Samples this old are only kept at " + QueryDuration.format(twice / 2) + " resolution.";
            if (needs.shortestRange > 0 && needs.shortestRange < twice) {
                note += " Range selectors shorter than " + QueryDuration.format(twice) + " find too few samples; widen them.";
            }
            notes = List.of(note);
        }
        return new ReadPlan(got, Math.max(lookback, 2 * got.millis()), notes);
    }

    /** The times the selectors of a query read, with offsets, @ modifiers and subqueries applied as the engine does. */
    static SelectorTimes.Span span(Expr expr, long start, long end, long step, long lookback) {
        try {
            Expr plan = Preprocessor.prepare(PromqlParser.parse(expr.toString()), start, end, step);
            SelectorTimes.Span span = new SelectorTimes(start, end, lookback).all(plan);
            if (span.start() != 0) {
                return span;
            }
        } catch (RuntimeException e) {
            // The engine reports what is wrong with the query.
        }
        return new SelectorTimes.Span(start - lookback, end);
    }
}
