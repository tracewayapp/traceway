package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** What one execution of a query shares between the evaluators of its subqueries. */
final class QueryContext {
    static final String DUPLICATE_LABELS = "vector cannot contain metrics with the same labelset";

    final EngineOptions options;
    final long lookback;
    final Annotations annotations = new Annotations();
    final SampleBudget budget;
    private final SeriesSource source;
    private final Interruption interruption;
    private final Map<Expr.VectorSelector, SelectHints> hints = new IdentityHashMap<>();
    private final Map<Expr.VectorSelector, List<StoredSeries>> selected = new IdentityHashMap<>();
    private final Map<Labels, Labels> withoutMetadata = new HashMap<>();

    QueryContext(
        EngineOptions options, long lookback, SeriesSource source, Interruption interruption,
        Expr expr, long start, long end, long step
    ) {
        this.options = options;
        this.lookback = lookback;
        this.source = source;
        this.interruption = interruption;
        this.budget = new SampleBudget(options.maxSamples());
        SelectorTimes times = new SelectorTimes(start, end, lookback);
        ExprPath.walk(expr, (node, path) -> {
            if (node instanceof Expr.VectorSelector selector) {
                hints.put(selector, hintsOf(selector, path, times, step));
            }
        });
    }

    private SelectHints hintsOf(Expr.VectorSelector selector, List<Expr> path, SelectorTimes times, long step) {
        long range = SelectorTimes.rangeAround(path);
        SelectorTimes.Span span = times.of(selector, path, range);
        long innerStep = SelectorTimes.subqueryStep(path, options.defaultSubqueryStep());
        boolean by = false;
        List<String> grouping = List.of();
        if (!path.isEmpty() && path.getLast() instanceof Expr.Aggregate aggregate) {
            by = !aggregate.without;
            grouping = aggregate.grouping;
        }
        return new SelectHints(span.start(), span.end(), innerStep == 0 ? step : innerStep, functionAround(path), grouping, by,
            range / 1_000_000);
    }

    private static String functionAround(List<Expr> path) {
        for (Expr node : path.reversed()) {
            switch (node) {
                case Expr.Aggregate a -> {
                    return a.op.toString();
                }
                case Expr.Call c -> {
                    return c.function.name();
                }
                case Expr.Binary b -> {
                    return "";
                }
                default -> { }
            }
        }
        return "";
    }

    void checkInterruption() {
        interruption.check("expression evaluation");
    }

    List<StoredSeries> select(Expr.VectorSelector selector) {
        List<StoredSeries> series = selected.get(selector);
        if (series == null) {
            try {
                series = select(hints.get(selector), selector.matchers);
            } catch (QueryException e) {
                throw e.kind() == QueryException.Kind.SOURCE
                    ? QueryException.source("expanding series: " + e.getMessage(), (RuntimeException) e.getCause()) : e;
            }
            selected.put(selector, series);
        }
        return series;
    }

    List<StoredSeries> select(SelectHints hint, List<Matcher> matchers) {
        try {
            return source.select(hint, matchers, annotations);
        } catch (QueryException e) {
            throw e;
        } catch (RuntimeException e) {
            throw QueryException.source(String.valueOf(e.getMessage()), e);
        }
    }

    /** The labels of a sample whose metric name no longer applies, unless names are dropped at the end of the query. */
    Labels unnamed(Labels metric) {
        return options.delayedNameRemoval() ? metric : withoutMetadata(metric);
    }

    Labels withoutMetadata(Labels metric) {
        return withoutMetadata.computeIfAbsent(metric, Labels::withoutMetadata);
    }

    /** The metric name for an annotation, which functions only know while names are kept. */
    String nameForAnnotation(Labels metric) {
        return options.delayedNameRemoval() ? metric.metricName() : "";
    }
}
