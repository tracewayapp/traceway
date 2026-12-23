package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Label;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.google.re2j.Pattern;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** {@code info()}: adds the labels of info metrics such as {@code target_info} to series of the same instance and job. */
final class InfoJoin {
    private static final String NAME = "__name__";
    private static final List<String> IDENTITY = List.of("instance", "job");
    private static final int JOB = 1;
    private static final int INSTANCE = 2;

    private final Evaluator evaluator;
    private final QueryContext query;
    private final Expr.Call call;
    private final List<Matcher> names;
    /** The matchers of the labels to add; all labels when empty. */
    private final List<Matcher> data = new ArrayList<>();
    private final Set<String> wanted = new HashSet<>();

    InfoJoin(Evaluator evaluator, Expr.Call call) {
        this.evaluator = evaluator;
        this.query = evaluator.query;
        this.call = call;
        List<Matcher> given = new ArrayList<>();
        if (call.args.size() > 1) {
            for (Matcher matcher : ((Expr.VectorSelector) call.args.get(1)).matchers) {
                if (matcher.name().equals(NAME)) {
                    given.add(matcher);
                } else {
                    data.add(matcher);
                    wanted.add(matcher.name());
                }
            }
        }
        names = nameMatchers(given);
    }

    private static List<Matcher> nameMatchers(List<Matcher> given) {
        if (given.isEmpty()) {
            return List.of(Matcher.equal(NAME, "target_info"));
        }
        if (given.stream().anyMatch(m -> m.type() == Matcher.Type.EQUAL || m.type() == Matcher.Type.REGEXP)) {
            return given;
        }
        List<Matcher> matchers = new ArrayList<>(given);
        matchers.addFirst(new Matcher(Matcher.Type.REGEXP, NAME, ".+_info"));
        return matchers;
    }

    private boolean isInfoMetric(Labels metric) {
        return names.stream().allMatch(m -> m.matches(metric.metricName()));
    }

    List<Series> run() {
        InfoReference reference = InfoReference.toSelectBy(call.args.getFirst());
        List<Series> base = evaluator.eval(call.args.getFirst());
        Set<Labels> infoMetrics = new HashSet<>();
        base.stream().map(Series::metric).filter(this::isInfoMetric).forEach(infoMetrics::add);
        return combine(base, read(base, infoMetrics, reference), infoMetrics);
    }

    private List<Series> read(List<Series> base, Set<Labels> infoMetrics, InfoReference reference) {
        long offset = reference.offset() / 1_000_000;
        long from = reference.timestamp() == null ? evaluator.start : reference.timestamp();
        long to = reference.timestamp() == null ? evaluator.end : reference.timestamp();
        SelectHints hints = new SelectHints(from - (query.lookback - 1) - offset, to - offset, evaluator.interval, "info",
            List.of(), false, 0);
        List<StoredSeries> stored = new ArrayList<>();
        for (List<Matcher> identity : identities(base, infoMetrics)) {
            List<Matcher> matchers = new ArrayList<>(identity);
            matchers.addAll(data);
            matchers.addAll(names);
            stored.addAll(query.select(hints, matchers));
        }
        List<Series> info = new ArrayList<>();
        for (StoredSeries s : stored) {
            Series series = sampleTimes(s, reference.timestamp(), offset);
            if (!series.isEmpty()) {
                info.add(series);
            }
        }
        return info;
    }

    /** The own times of the samples of an info metric, in milliseconds. The newest of several wins. */
    private Series sampleTimes(StoredSeries stored, Long timestamp, long offset) {
        query.checkInterruption();
        SeriesReader reader = new SeriesReader(stored, query.lookback, false);
        Series times = new Series(stored.metric(), false);
        for (long time = evaluator.start; time <= evaluator.end; time += evaluator.interval) {
            int i = reader.find((timestamp == null ? time : timestamp) - offset);
            if (i < 0) {
                continue;
            }
            if (stored.histogram(i) != null) {
                throw QueryException.execution("this should be an info metric, with float samples: " + stored.metric());
            }
            query.budget.add(1);
            times.add(time, stored.times()[i], null, evaluator.steps());
        }
        return times;
    }

    /** Matchers for the info series of all base series, one set per combination of identifying labels they have. */
    private static List<List<Matcher>> identities(List<Series> base, Set<Labels> infoMetrics) {
        Map<Integer, List<Set<String>>> valuesByPresence = new TreeMap<>();
        for (Series series : base) {
            String instance = series.metric().get("instance");
            String job = series.metric().get("job");
            int presence = (instance.isEmpty() ? 0 : INSTANCE) | (job.isEmpty() ? 0 : JOB);
            if (presence != 0 && !infoMetrics.contains(series.metric())) {
                List<Set<String>> values =
                    valuesByPresence.computeIfAbsent(presence, p -> List.of(new TreeSet<>(), new TreeSet<>()));
                values.get(0).add(instance);
                values.get(1).add(job);
            }
        }
        List<List<Matcher>> sets = new ArrayList<>();
        valuesByPresence.forEach((presence, values) -> sets.add(List.of(
            matcher("instance", (presence & INSTANCE) != 0, values.get(0)), matcher("job", (presence & JOB) != 0, values.get(1)))));
        return sets;
    }

    private static Matcher matcher(String label, boolean present, Set<String> values) {
        return present
            ? new Matcher(Matcher.Type.REGEXP, label, String.join("|", values.stream().map(Pattern::quote).toList()))
            : Matcher.equal(label, "");
    }

    private static Labels identity(Labels metric) {
        return metric.matching(true, IDENTITY);
    }

    private List<Series> combine(List<Series> base, List<Series> info, Set<Labels> infoMetrics) {
        SampleBudget budget = query.budget;
        int before = budget.current;
        int held = before;
        Set<String> infoNames = new LinkedHashSet<>();
        info.forEach(s -> infoNames.add(s.metric().metricName()));
        List<SeriesCursor> baseCursors = SeriesCursor.of(base);
        List<SeriesCursor> infoCursors = SeriesCursor.of(info);
        MatrixBuilder result = new MatrixBuilder(evaluator.steps());
        for (long time = evaluator.start; time <= evaluator.end; time += evaluator.interval) {
            query.checkInterruption();
            budget.current = held;
            List<Sample> baseVector = SeriesCursor.gather(baseCursors, time, budget);
            List<Sample> infoVector = SeriesCursor.gather(infoCursors, time, budget);
            if (baseVector.isEmpty()) {
                continue;
            }
            Map<String, Map<Labels, Sample>> newest = newest(infoVector);
            for (Sample sample : baseVector) {
                Sample joined = infoMetrics.contains(sample.metric()) ? sample : join(sample, infoNames, newest);
                if (joined != null) {
                    result.add(joined, time);
                    held += joined.sampleCost();
                    budget.current += joined.sampleCost();
                }
            }
            budget.check();
        }
        List<Series> matrix = result.build();
        budget.current = before + (int) Series.sampleCost(matrix);
        return matrix;
    }

    private static Map<String, Map<Labels, Sample>> newest(List<Sample> info) {
        Map<String, Map<Labels, Sample>> newest = new HashMap<>();
        for (Sample sample : info) {
            newest.computeIfAbsent(sample.metric().metricName(), n -> new HashMap<>())
                .merge(identity(sample.metric()), sample, (known, added) -> {
                    if (known.value() == added.value()) {
                        throw QueryException.execution("found duplicate series for info metric: existing " + known.metric() + " @ "
                            + (long) known.value() + ", new " + added.metric() + " @ " + (long) added.value());
                    }
                    return known.value() > added.value() ? known : added;
                });
        }
        return newest;
    }

    /** The sample with the labels of its info metrics, or null when it lacks one it should have. */
    private Sample join(Sample sample, Set<String> infoNames, Map<String, Map<Labels, Sample>> newest) {
        Labels identity = identity(sample.metric());
        Map<String, String> added = new LinkedHashMap<>();
        boolean found = false;
        for (String name : infoNames) {
            Sample info = newest.getOrDefault(name, Map.of()).get(identity);
            if (info == null) {
                continue;
            }
            found = true;
            for (Label label : info.metric()) {
                if (Labels.isMetadata(label.name()) || !wanted.isEmpty() && !wanted.contains(label.name())) {
                    continue;
                }
                String known = added.get(label.name());
                if (known != null && !known.equals(label.value())) {
                    throw QueryException.execution("conflicting label: " + label.name());
                }
                if (!sample.metric().has(label.name())) {
                    added.put(label.name(), label.value());
                }
            }
        }
        if (!found && !data.stream().allMatch(m -> m.matches(""))) {
            return null;
        }
        LabelsBuilder labels = new LabelsBuilder(sample.metric());
        added.forEach(labels::set);
        return new Sample(labels.build(), sample.time(), sample.value(), sample.histogram(), sample.dropName());
    }
}
