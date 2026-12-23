package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.PositionRange;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;
import com.tracewayapp.traceway.queries.text.GoFloat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Evaluates one aggregation over all steps. */
final class AggregateEvaluation {
    private final Evaluator evaluator;
    private final QueryContext query;
    private final Expr.Aggregate expr;
    private final List<String> grouping;

    AggregateEvaluation(Evaluator evaluator, Expr.Aggregate expr) {
        this.evaluator = evaluator;
        this.query = evaluator.query;
        this.expr = expr;
        this.grouping = new ArrayList<>(expr.grouping);
    }

    List<Series> run() {
        if (expr.op == TokenType.COUNT_VALUES) {
            return countValues();
        }
        SampleBudget budget = query.budget;
        int before = budget.current;
        AggregationParameter param =
            new AggregationParameter(expr.param == null ? List.of() : evaluator.eval(expr.param));
        List<Series> input = evaluator.eval(expr.expr);
        List<Labels> groups = input.stream().map(s -> groupOf(s.metric())).toList();
        List<Series> result = Ranking.handles(expr.op) ? rank(input, groups, param) : aggregate(input, groups, param);
        budget.current = before + (int) Series.sampleCost(result);
        return result;
    }

    private Labels groupOf(Labels metric) {
        LabelsBuilder builder = new LabelsBuilder(metric);
        return expr.without ? builder.delete(grouping).build().withoutMetadata() : builder.keep(grouping).build();
    }

    private List<Series> aggregate(List<Series> input, List<Labels> groups, AggregationParameter param) {
        if (expr.op == TokenType.QUANTILE) {
            checkQuantile(param);
        }
        Map<Labels, Integer> indexes = new LinkedHashMap<>();
        List<Series> result = new ArrayList<>();
        int[] groupIndex = new int[input.size()];
        for (int i = 0; i < groupIndex.length; i++) {
            groupIndex[i] = indexes.computeIfAbsent(groups.get(i), group -> {
                result.add(new Series(group, false));
                return result.size() - 1;
            });
        }
        List<SeriesCursor> cursors = SeriesCursor.of(input);
        PositionRange position = expr.expr.range();
        int step = 0;
        for (long time = evaluator.start; time <= evaluator.end; time += evaluator.interval) {
            query.checkInterruption();
            double value = param.at(step++);
            Aggregation[] aggregations = new Aggregation[result.size()];
            for (int i = 0; i < groupIndex.length; i++) {
                Sample sample = cursors.get(i).take(time);
                if (sample != null) {
                    int g = groupIndex[i];
                    if (aggregations[g] == null) {
                        aggregations[g] = Aggregation.of(expr.op, value, query.annotations, position);
                    }
                    aggregations[g].add(sample);
                }
            }
            for (int g = 0; g < aggregations.length; g++) {
                Aggregation aggregation = aggregations[g];
                if (aggregation != null && aggregation.finish()) {
                    Series series = result.get(g);
                    series.add(time, aggregation.value, aggregation.histogram, evaluator.steps());
                    series.rename(series.metric(), aggregation.dropName);
                }
            }
            query.budget.check();
        }
        result.removeIf(Series::isEmpty);
        return result;
    }

    private void checkQuantile(AggregationParameter param) {
        PositionRange position = expr.param.range();
        if (param.hasNaN()) {
            query.annotations.add(Annotation.invalidQuantile(Double.NaN, position));
        }
        if (param.max() > 1) {
            query.annotations.add(Annotation.invalidQuantile(param.max(), position));
        }
        if (param.min() < 0) {
            query.annotations.add(Annotation.invalidQuantile(param.min(), position));
        }
    }

    private List<Series> rank(List<Series> input, List<Labels> groups, AggregationParameter param) {
        Ranking ranking = new Ranking(expr, input.size(), query.annotations);
        if (!ranking.accepts(param)) {
            return new ArrayList<>();
        }
        List<SeriesCursor> cursors = SeriesCursor.of(input);
        MatrixBuilder result = new MatrixBuilder(evaluator.steps());
        int step = 0;
        for (long time = evaluator.start; time <= evaluator.end; time += evaluator.interval) {
            query.checkInterruption();
            List<Sample> samples = new ArrayList<>();
            List<Labels> sampleGroups = new ArrayList<>();
            for (int i = 0; i < cursors.size(); i++) {
                Sample sample = cursors.get(i).take(time);
                if (sample != null) {
                    samples.add(sample);
                    sampleGroups.add(groups.get(i));
                }
            }
            List<Sample> picked = ranking.pick(samples, sampleGroups, param.at(step++));
            if (evaluator.isInstant()) {
                return new ArrayList<>(picked.stream().map(Series::of).toList());
            }
            for (Sample sample : picked) {
                result.add(sample, time);
            }
            query.budget.check();
        }
        return result.build();
    }

    private List<Series> countValues() {
        String label = ((Expr.StringLiteral) expr.param).value;
        if (!Labels.isValidName(label)) {
            throw QueryException.execution("invalid label name " + expr.param);
        }
        if (!expr.without) {
            grouping.add(label);
        }
        return evaluator.evalSteps(List.of(expr.expr), step -> {
            Map<Labels, Integer> counts = new LinkedHashMap<>();
            for (Sample sample : step.vector(0)) {
                String value = sample.histogram() == null ? GoFloat.f(sample.value()) : sample.histogram().toString();
                counts.merge(groupOf(new LabelsBuilder(sample.metric()).set(label, value).build()), 1, Integer::sum);
            }
            counts.forEach((group, count) -> step.out.add(Sample.of(group, count, false)));
        });
    }
}
