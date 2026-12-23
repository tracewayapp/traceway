package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.ValueType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Evaluates PromQL over the series of a {@link SeriesSource}, as Prometheus does. Times are in milliseconds. */
public final class Engine {
    /** A value and the remarks made while it was computed. */
    public record Result(QueryValue value, Annotations annotations) {}

    private final EngineOptions options;

    public Engine(EngineOptions options) {
        this.options = options;
    }

    /** Evaluates at one time. The expression is changed on the way, so it serves one evaluation. */
    public Result instant(Expr expr, long time, long lookback, SeriesSource source, Interruption interruption) {
        Run run = new Run(expr, time, time, 0, lookback, source, interruption);
        return new Result(run.instant(expr.type()), run.query.annotations);
    }

    /** Evaluates at every step from start to end. The expression is changed on the way, so it serves one evaluation. */
    public Result range(
        Expr expr, long start, long end, long step, long lookback, SeriesSource source, Interruption interruption
    ) {
        requireRangeable(expr);
        Run run = new Run(expr, start, end, step, lookback, source, interruption);
        List<Series> matrix = run.evaluate();
        run.query.checkInterruption();
        return new Result(sorted(matrix), run.query.annotations);
    }

    /** Throws for an expression whose value cannot be computed step by step. */
    public static void requireRangeable(Expr expr) {
        if (expr.type() != ValueType.VECTOR && expr.type() != ValueType.SCALAR) {
            throw QueryException.execution("invalid expression type \"" + expr.type().documented()
                + "\" for range query, must be Scalar or instant Vector");
        }
    }

    private static QueryValue.Matrix sorted(List<Series> matrix) {
        List<Series> sorted = new ArrayList<>(matrix);
        sorted.sort(Comparator.comparing(Series::metric, Labels::compareTo));
        return new QueryValue.Matrix(sorted);
    }

    private final class Run {
        private final Expr root;
        private final long start;
        private final QueryContext query;
        private final Evaluator evaluator;

        Run(Expr expr, long start, long end, long step, long lookback, SeriesSource source, Interruption interruption) {
            interruption.check("query execution");
            this.root = Preprocessor.prepare(expr, start, end, step);
            this.start = start;
            this.query = new QueryContext(options, lookback, source, interruption, root, start, end, step);
            SelectorTimes.applyAtModifiers(start, root);
            this.evaluator = new Evaluator(query, start, end, start == end && step == 0 ? 1 : step);
        }

        QueryValue instant(ValueType type) {
            if (type == ValueType.STRING) {
                return new QueryValue.Text(start, text(root));
            }
            List<Series> matrix = evaluate();
            return switch (type) {
                case VECTOR -> new QueryValue.Vector(matrix.stream().map(this::sampleOf).toList());
                case SCALAR -> new QueryValue.Scalar(start, matrix.getFirst().floats().value(0));
                default -> sorted(matrix);
            };
        }

        private Sample sampleOf(Series series) {
            return series.histograms().isEmpty()
                ? new Sample(series.metric(), start, series.floats().value(0), null, series.dropName())
                : new Sample(series.metric(), start, 0, series.histograms().value(0), series.dropName());
        }

        List<Series> evaluate() {
            List<Series> matrix = evaluator.eval(root);
            if (!options.delayedNameRemoval()) {
                return matrix;
            }
            for (Series series : matrix) {
                if (series.dropName()) {
                    series.rename(series.metric().withoutMetadata(), true);
                }
            }
            return MatrixBuilder.merge(matrix);
        }

        private static String text(Expr expr) {
            Expr inner = expr;
            while (!(inner instanceof Expr.StringLiteral literal)) {
                inner = inner.children().getFirst();
            }
            return literal.value;
        }
    }
}
