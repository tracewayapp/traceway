package com.tracewayapp.traceway.query.promql.engine;

import com.google.re2j.Matcher;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.query.promql.parser.Expr;
import com.tracewayapp.traceway.query.text.QueryRegex;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** {@code label_replace} and {@code label_join}, which write one label of every series. */
final class LabelFunctions {
    private LabelFunctions() {}

    static List<Series> replace(Evaluator evaluator, Expr.Call call) {
        String target = string(call, 1);
        String replacement = string(call, 2);
        String source = string(call, 3);
        String pattern = string(call, 4);
        QueryRegex regex;
        try {
            regex = QueryRegex.compile("^(?s:" + pattern + ")$");
        } catch (QueryRegex.SyntaxException e) {
            throw QueryException.execution("invalid regular expression in label_replace(): " + pattern);
        }
        if (!Labels.isValidName(target)) {
            throw QueryException.execution("invalid destination label name in label_replace(): " + target);
        }
        return write(evaluator, call, target, metric -> {
            Matcher match = regex.pattern().matcher(metric.get(source));
            return match.find() ? regex.expand(replacement, match) : null;
        });
    }

    static List<Series> join(Evaluator evaluator, Expr.Call call) {
        String target = string(call, 1);
        String separator = string(call, 2);
        List<String> sources = new ArrayList<>();
        for (int i = 3; i < call.args.size(); i++) {
            String source = string(call, i);
            if (!Labels.isValidName(source)) {
                throw QueryException.execution("invalid source label name in label_join(): " + source);
            }
            sources.add(source);
        }
        if (!Labels.isValidName(target)) {
            throw QueryException.execution("invalid destination label name in label_join(): " + target);
        }
        return write(evaluator, call, target, metric -> String.join(separator, sources.stream().map(metric::get).toList()));
    }

    /** {@code value} returns null to leave a series as it is. */
    private static List<Series> write(Evaluator evaluator, Expr.Call call, String target, Function<Labels, String> value) {
        List<Series> matrix = evaluator.eval(call.args.getFirst());
        for (Series series : matrix) {
            String text = value.apply(series.metric());
            if (text != null) {
                series.rename(new LabelsBuilder(series.metric()).set(target, text).build(),
                    !target.equals("__name__") && series.dropName());
            }
        }
        return MatrixBuilder.merge(matrix);
    }

    private static String string(Expr.Call call, int argument) {
        Expr arg = call.args.get(argument);
        while (true) {
            switch (arg) {
                case Expr.Paren paren -> arg = paren.expr;
                case Expr.StepInvariant invariant -> arg = invariant.expr;
                default -> {
                    return ((Expr.StringLiteral) arg).value;
                }
            }
        }
    }
}
