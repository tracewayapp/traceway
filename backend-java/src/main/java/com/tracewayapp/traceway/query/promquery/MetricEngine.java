package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.query.DeepStack;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.promql.engine.Annotation;
import com.tracewayapp.traceway.query.promql.engine.Annotations;
import com.tracewayapp.traceway.query.promql.engine.Engine;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.engine.QueryException;
import com.tracewayapp.traceway.query.promql.engine.SelectorTimes;
import com.tracewayapp.traceway.query.promql.engine.SeriesSource;
import com.tracewayapp.traceway.query.promql.labels.Label;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.promql.parser.Expr;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.telemetry.MetricStore;
import com.tracewayapp.traceway.repositories.telemetry.sql.StoreException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Runs PromQL queries and lookups against a {@link MetricStore}. */
@Component
class MetricEngine {
    static final long DEFAULT_LOOKBACK = Duration.ofMinutes(5).toMillis();


    private final MetricStore store;
    private final ReadLimits limits;

    @Autowired
    MetricEngine(MetricStore store) {
        this(store, ReadLimits.DEFAULT);
    }

    MetricEngine(MetricStore store, ReadLimits limits) {
        this.store = store;
        this.limits = limits;
    }

    PromResult run(PromRequest request) {
        int length = request.query() == null ? 0 : request.query().length();
        return DeepStack.call(length, () -> evaluate(request));
    }

    private PromResult evaluate(PromRequest request) {
        Expr expr = request.expr() == null ? PromQuery.parse(request.query()) : request.expr();
        Map<String, String> filters = request.tagFilters() == null ? Map.of() : request.tagFilters();
        // It would become the query's metric name matcher instead of restricting the series by a stored tag.
        if (filters.containsKey(Labels.METRIC_NAME)) {
            throw QueryError.badData("a tag filter cannot be named " + Labels.METRIC_NAME);
        }
        addFilters(expr, filters);
        expr = NegatedExtremes.rewrite(expr);
        long end = request.end().toEpochMilli();
        long step = request.step() == null ? 0 : request.step().toMillis();
        long start = step == 0 ? end : request.start().toEpochMilli();
        long lookback = request.lookback() == null || !request.lookback().isPositive()
            ? DEFAULT_LOOKBACK : request.lookback().toMillis();
        ReadPlan plan = ReadPlan.of(store, expr, start, end, step, lookback);
        SelectorTimes.Span span = ReadPlan.span(expr, start, end, step, plan.lookback());
        Interruption interruption = bounded(request.interruption());
        SeriesSource source = new MetricSource(store, limits, new MetricSource.Scope(request.projectId(), plan.resolution(),
            span.start(), span.end(), request.counters() == null ? Set.of() : request.counters(),
            request.requireDistinctCounters(), MetricNames.of(expr)), interruption);
        Engine.Result result;
        try {
            result = PromqlRun.execute(expr, start, end, step, plan.lookback(), source, interruption);
        } catch (QueryError e) {
            throw e;
        } catch (RuntimeException e) {
            throw classify(e, interruption);
        }
        Annotations.Messages messages = result.annotations().messages(request.query(), 10, 10);
        List<String> warnings = new ArrayList<>(plan.notes());
        warnings.addAll(messages.warnings());
        return new PromResult(result.value(), warnings, messages.infos(), plan.resolution().duration());
    }

    private static Interruption bounded(Interruption outer) {
        return outer == null ? Interruption.after(PromQuery.TIMEOUT) : outer.within(PromQuery.TIMEOUT);
    }

    private static QueryError classify(RuntimeException e, Interruption interruption) {
        QueryException.Kind kind = e instanceof QueryException q ? q.kind() : null;
        Throwable cause = kind == QueryException.Kind.SOURCE ? e.getCause() : e;
        if (cause instanceof ReadLimits.Exceeded || kind == QueryException.Kind.TOO_MANY_SAMPLES) {
            return new QueryError(QueryError.Type.EXECUTION, e.getMessage(), e);
        }
        if (kind == QueryException.Kind.CANCELED) {
            return new QueryError(QueryError.Type.CANCELED, e.getMessage(), e);
        }
        if (kind == QueryException.Kind.TIMEOUT || interruption.isExpired()) {
            return new QueryError(QueryError.Type.TIMEOUT, "the query timed out after " + PromQuery.TIMEOUT.toSeconds()
                + "s; shorten the range or add label matchers", e);
        }
        boolean internal = cause instanceof StoreException || kind == null;
        return new QueryError(internal ? QueryError.Type.INTERNAL : QueryError.Type.EXECUTION, String.valueOf(e.getMessage()), e);
    }

    private static void addFilters(Expr expr, Map<String, String> filters) {
        if (filters.isEmpty()) {
            return;
        }
        Map<String, String> sorted = new TreeMap<>(ByteText::compare);
        sorted.putAll(filters);
        expr.walk(node -> {
            if (node instanceof Expr.VectorSelector selector) {
                selector.matchers = new ArrayList<>(selector.matchers);
                sorted.forEach((key, value) -> selector.matchers.add(Matcher.equal(key, value)));
            }
        });
    }

    /** A label named in {@code asked} is shown under that spelling, as a query that writes it would show it. */
    MetricLookup.Answer<Labels> series(MetricLookup lookup, String... asked) {
        List<List<Matcher>> selectors = lookup.selectors().isEmpty() ? List.of(List.of()) : lookup.selectors();
        if (selectors.size() > PromQuery.MAX_MATCH_SELECTORS) {
            throw QueryError.badData(selectors.size() + " match[] selectors were sent; send at most " + PromQuery.MAX_MATCH_SELECTORS);
        }
        MetricNames names = new MetricNames();
        lookup.selectors().forEach(names::addMatchers);
        for (String name : asked) {
            names.addLabel(name);
        }
        Interruption interruption = bounded(lookup.interruption());
        MetricSource source = new MetricSource(store, limits, new MetricSource.Scope(lookup.projectId(), Resolution.DAY,
            lookup.start().toEpochMilli(), lookup.end().toEpochMilli(), Set.of(), false, names), interruption);
        Annotations annotations = new Annotations();
        TreeSet<Labels> found = new TreeSet<>();
        boolean cut = false;
        for (List<Matcher> selector : selectors) {
            try {
                found.addAll(source.labels(selector.isEmpty() ? List.of(EVERY_METRIC) : selector, annotations));
            } catch (RuntimeException e) {
                throw classify(e, interruption);
            }
            // Each answer is the first of its series in label order, so the first of the union are among them.
            while (found.size() > limits.metadataSeries()) {
                found.pollLast();
                cut = true;
            }
        }
        if (cut) {
            annotations.add(Annotation.unpositioned("PromQL warning: more than " + limits.metadataSeries()
                + " series match; the answer covers the first " + limits.metadataSeries()));
        }
        return new MetricLookup.Answer<>(List.copyOf(found), annotations.messages("", 10, 0).warnings());
    }

    private static final Matcher EVERY_METRIC = new Matcher(Matcher.Type.REGEXP, Labels.METRIC_NAME, ".+");

    MetricLookup.Answer<String> labelNames(MetricLookup lookup) {
        MetricLookup.Answer<Labels> series = series(lookup);
        Set<String> names = new TreeSet<>(ByteText::compare);
        for (Labels labels : series.values()) {
            for (Label label : labels) {
                names.add(label.name());
            }
        }
        return new MetricLookup.Answer<>(List.copyOf(names), series.warnings());
    }

    MetricLookup.Answer<String> labelValues(MetricLookup lookup, String name) {
        MetricLookup.Answer<Labels> series = series(lookup, name);
        Set<String> values = new TreeSet<>(ByteText::compare);
        for (Labels labels : series.values()) {
            if (labels.has(name)) {
                values.add(labels.get(name));
            }
        }
        return new MetricLookup.Answer<>(List.copyOf(values), series.warnings());
    }
}
