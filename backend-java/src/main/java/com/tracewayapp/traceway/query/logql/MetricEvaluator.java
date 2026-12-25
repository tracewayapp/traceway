package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.promql.engine.Annotations;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.engine.SelectHints;
import com.tracewayapp.traceway.query.promql.engine.SeriesSource;
import com.tracewayapp.traceway.query.promql.engine.StoredSeries;
import com.tracewayapp.traceway.query.promql.labels.Label;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.repositories.telemetry.LogStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Evaluates the range aggregations of one query at its evaluation times and hands their series to the PromQL engine. */
final class MetricEvaluator implements SeriesSource {
    private static final long MILLI = QueryDuration.MILLISECOND;
    /** A sum by more labels streams its lines: SQL would compute every one of them for every line. */
    private static final int MAX_SQL_LABELS = 8;
    private static final String SERVICE_FILTER = "server_name";

    private final LogStore store;
    private final LogLimits limits;
    private final UUID projectId;
    private final Map<String, String> filters;
    private final Interruption interruption;
    /** In milliseconds. */
    private final long[] times;
    private final MetricQuery.Context context;
    private final ReadCounter counter;
    private final List<List<StoredSeries>> series = new ArrayList<>();
    private long points;
    private long labelBytes;

    MetricEvaluator(LogStore store, LogLimits limits, MetricRequest request, long[] times, Interruption interruption) {
        this.store = store;
        this.limits = limits;
        this.projectId = request.projectId();
        this.filters = request.tagFilters() == null ? Map.of() : request.tagFilters();
        this.interruption = interruption;
        this.times = times;
        this.context = request.query().context();
        this.counter = new ReadCounter(limits.lines());
        List<RangeAggregation> aggregations = request.query().aggregations();
        for (int i = 0; i < aggregations.size(); i++) {
            Aggregation aggregation = new Aggregation(i, aggregations.get(i));
            series.add(aggregation.evaluate());
        }
    }

    LogStats stats() {
        return counter.stats();
    }

    @Override
    public List<StoredSeries> select(SelectHints hints, List<Matcher> matchers, Annotations annotations) {
        for (Matcher matcher : matchers) {
            if (matcher.name().equals(Labels.METRIC_NAME)) {
                return series.get(MetricQuery.indexOf(matcher.value()));
            }
        }
        return List.of();
    }

    /** The PromQL engine only counts samples once they all exist. */
    private void countPoints(int more) {
        points += more;
        if (points > limits.points()) {
            throw QueryError.execution("the range aggregations produce more than " + limits.points()
                + " samples; shorten the range, raise the step or aggregate with sum by (...)");
        }
    }

    /**
     * Whether a line has every tag filter's attribute by its exact name. Matching the escaped name, or one scope when two
     * disagree, could show a shared dashboard's viewer the lines of another account.
     */
    private boolean passesFilters(LogLine line) {
        for (Map.Entry<String, String> filter : filters.entrySet()) {
            if (filter.getKey().equals(SERVICE_FILTER)) {
                if (!line.serviceName().equals(filter.getValue())) {
                    return false;
                }
                continue;
            }
            boolean found = false;
            for (Map<String, String> attributes : List.of(line.resourceAttributes(), line.logAttributes(), line.scopeAttributes())) {
                String value = attributes.get(filter.getKey());
                if (value != null && !value.equals(filter.getValue())) {
                    return false;
                }
                found |= value != null;
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    private static Instant instant(long millis, long offset) {
        return Instant.ofEpochMilli(millis).plusNanos(offset);
    }

    private static boolean fitsNanos(Instant time) {
        long seconds = time.getEpochSecond();
        return seconds > Long.MIN_VALUE / QueryDuration.SECOND && seconds < Long.MAX_VALUE / QueryDuration.SECOND;
    }

    private static Labels pick(List<String> names, java.util.function.UnaryOperator<String> value) {
        List<Label> labels = new ArrayList<>(names.size());
        for (String name : names) {
            String found = value.apply(name);
            if (!found.isEmpty()) {
                labels.add(new Label(name, found));
            }
        }
        return Labels.of(labels);
    }

    /** One range aggregation. */
    private final class Aggregation {
        private final int index;
        private final RangeAggregation aggregation;
        private final List<String> summedBy;
        private final Map<Labels, Samples> groups = new LinkedHashMap<>();

        Aggregation(int index, RangeAggregation aggregation) {
            this.index = index;
            this.aggregation = aggregation;
            this.summedBy = context.summedBy(index);
        }

        List<StoredSeries> evaluate() {
            Instant after = instant(times[0], -aggregation.offset()).minusNanos(aggregation.range());
            Instant until = instant(times[times.length - 1], -aggregation.offset());
            if (!fitsNanos(after) || !fitsNanos(until)) {
                throw QueryError.badData("the log window is outside the nanosecond timestamp range");
            }
            QueryPlan plan = plan();
            plan.requireNarrowSearch(Duration.between(after, until));
            long step = times.length > 1 ? (times[1] - times[0]) * MILLI : 0;
            if (countsInSql(plan, step) && count(plan, after, until, step)) {
                return evaluateGroups();
            }
            LogSelect select = new LogSelect(plan.filter(projectId, after, until), LogSelect.Order.NONE, 0);
            long origin = nanos(after);
            // When the step exceeds the range, a line between two windows must add neither a series nor an error.
            long gap = step > aggregation.range() ? step : 0;
            Samples absence = new Samples();
            store.stream(select, interruption, line -> {
                counter.add(line);
                if (gap == 0 || (line.nanos() - origin - 1) % gap < aggregation.range()) {
                    read(line, absence);
                }
                return true;
            });
            return aggregation.isAbsence() ? absent(absence) : evaluateGroups();
        }

        private static long nanos(Instant time) {
            return time.getEpochSecond() * QueryDuration.SECOND + time.getNano();
        }

        private QueryPlan plan() {
            QueryPlan plan = QueryPlan.of(aggregation.expr());
            filters.forEach((key, value) -> {
                // Only the service can be told without looking at the attributes.
                if (key.equals(SERVICE_FILTER) && !value.isEmpty() && !value.equals(LineLabels.UNKNOWN_SERVICE)) {
                    plan.add(new LogCondition(LogField.SERVICE, List.of(value), false));
                } else {
                    plan.requireLineCheck();
                }
            });
            return plan;
        }

        private void read(LogLine line, Samples absence) {
            LogExpr expr = aggregation.expr();
            LineLabels labels = passesFilters(line) ? LineLabels.of(line) : null;
            String text = labels != null && labels.matches(expr.matchers()) ? expr.process(line, labels) : null;
            if (text == null) {
                return;
            }
            double value = 1;
            if (expr.unwrap() != null) {
                value = expr.unwrap().value(labels);
                for (LabelFilter filter : expr.afterUnwrap()) {
                    if (!filter.test(labels)) {
                        return;
                    }
                }
                labels.remove(expr.unwrap().label());
            } else if (aggregation.countsBytes()) {
                value = ByteText.utf8Length(text);
            }
            if (labels.hasError()) {
                throw pipelineError(labels);
            }
            if (aggregation.isAbsence()) {
                absence.add(line.nanos(), 1);
            } else {
                add(labelsOf(labels), line.nanos(), value);
            }
        }

        private static QueryError pipelineError(LineLabels labels) {
            String details = labels.get(LineLabels.ERROR_DETAILS);
            return QueryError.execution("pipeline error: '" + labels.get(LineLabels.ERROR) + "'"
                + (details.isEmpty() ? "" : " (" + details + ")") + " for series: '" + labels.ofKind(LineLabels.Kind.STREAM)
                + "'. Use a label filter to skip this error, as in | __error__=\"\"");
        }

        /**
         * The labels a sample is grouped under: the aggregation's own grouping, else the labels a sum around it keeps, else
         * the stream and parsed labels and the metadata the query names.
         */
        private Labels labelsOf(LineLabels labels) {
            Grouping grouping = aggregation.grouping();
            if (grouping != null && !grouping.without()) {
                return pick(grouping.labels(), labels::get);
            }
            if (grouping == null && summedBy != null && aggregation.isAdditive()) {
                return pick(summedBy, labels::get);
            }
            return labels.select((name, entry) -> (grouping == null || !grouping.labels().contains(name))
                && (entry.kind() != LineLabels.Kind.METADATA || context.names(name)));
        }

        private void add(Labels labels, long time, double value) {
            Samples samples = groups.get(labels);
            if (samples == null) {
                if (groups.size() >= limits.series()) {
                    throw QueryError.execution("the range aggregation produces more than " + limits.series()
                        + " series; aggregate it with sum by (service_name)");
                }
                // The series of all range aggregations are held until PromQL is done.
                for (Label label : labels) {
                    labelBytes += ByteText.utf8Length(label.name()) + ByteText.utf8Length(label.value()) + 2;
                }
                if (labelBytes > limits.resultBytes()) {
                    throw QueryError.execution("metric labels exceed the query budget; aggregate with sum by (service_name) or drop unused labels");
                }
                samples = new Samples();
                groups.put(labels, samples);
            }
            samples.add(time, value);
        }

        private boolean countsInSql(QueryPlan plan, long step) {
            return limits.countsInSql() && summedBy != null && summedBy.size() <= MAX_SQL_LABELS && plan.isExact()
                && aggregation.grouping() == null && aggregation.isCount() && step <= aggregation.range()
                && summedBy.stream().allMatch(label -> LogField.of(label) != null);
        }

        /**
         * Reads the lines as counts per bucket. The buckets are as wide as the largest duration both the range and the step
         * are multiples of, so every window is a run of whole ones. Returns false when that takes too many.
         */
        private boolean count(QueryPlan plan, Instant after, Instant until, long step) {
            List<LogField> fields = summedBy.stream().map(LogField::of).toList();
            long width = gcd(aggregation.range(), step);
            long origin = nanos(after);
            List<LogCount.Row> rows;
            try {
                rows = store.count(new LogCount(plan.filter(projectId, after, until), origin, width, fields,
                    limits.lines() - counter.lines() + 1, limits.countRows() + 1, limits.resultBytes()), interruption);
            } catch (LogCount.TooWideException e) {
                return false;
            }
            if (rows.size() > limits.countRows()) {
                return false;
            }
            for (LogCount.Row row : rows) {
                counter.add(row.lines(), row.bytes());
                List<Label> labels = new ArrayList<>();
                for (int i = 0; i < fields.size(); i++) {
                    String value = fields.get(i).label(row.values().get(i));
                    if (!value.isEmpty()) {
                        labels.add(new Label(summedBy.get(i), value));
                    }
                }
                // A bucket counts as one weighted sample at its end.
                add(Labels.of(labels), origin + row.bucket() * width, aggregation.countsBytes() ? row.bytes() : row.lines());
            }
            return true;
        }

        private static long gcd(long a, long b) {
            while (b != 0) {
                long rest = a % b;
                a = b;
                b = rest;
            }
            return a;
        }

        private Labels named(Labels labels) {
            return new LabelsBuilder(labels).set(Labels.METRIC_NAME, MetricQuery.placeholder(index)).build();
        }

        private List<StoredSeries> evaluateGroups() {
            RangeWindows ranges = new RangeWindows(aggregation, times, interruption);
            List<StoredSeries> result = new ArrayList<>(groups.size());
            groups.forEach((labels, samples) -> {
                interruption.check("range aggregation");
                StoredSeries windows = ranges.evaluate(named(labels), samples);
                countPoints(windows.times().length);
                if (windows.times().length > 0) {
                    result.add(windows);
                }
            });
            return result;
        }

        /** 1 at every evaluation time whose window has no line, labelled with the selector's equality matchers, as Loki does. */
        private List<StoredSeries> absent(Samples lines) {
            lines.sort();
            long[] at = new long[times.length];
            int count = 0;
            int low = 0;
            for (long time : times) {
                long end = time * MILLI - aggregation.offset();
                while (low < lines.size() && lines.time(low) <= end - aggregation.range()) {
                    low++;
                }
                if (low == lines.size() || lines.time(low) > end) {
                    at[count++] = time;
                }
            }
            if (count == 0) {
                return List.of();
            }
            countPoints(count);
            Map<String, String> labels = new TreeMap<>();
            for (Matcher matcher : aggregation.expr().matchers()) {
                if (matcher.type() == Matcher.Type.EQUAL && !matcher.value().isEmpty()) {
                    labels.put(matcher.name(), matcher.value());
                }
            }
            double[] ones = new double[count];
            Arrays.fill(ones, 1);
            return List.of(new StoredSeries(named(Labels.of(labels)), Arrays.copyOf(at, count), ones));
        }
    }
}
