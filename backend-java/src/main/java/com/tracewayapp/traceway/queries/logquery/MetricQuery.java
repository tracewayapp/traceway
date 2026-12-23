package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.engine.ExprPath;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.ParseException;
import com.tracewayapp.traceway.queries.promql.parser.PromqlParser;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;
import com.tracewayapp.traceway.queries.promql.parser.ValueType;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A parsed LogQL metric query, split in two: its range aggregations, which read logs, and the PromQL around them, in which
 * each one is the selector {@code __logql_<index>__}.
 */
public final class MetricQuery implements LogqlQuery {
    private static final Pattern PLACEHOLDER = Pattern.compile("__logql_([0-9]+)__");

    private final Expr expr;
    private final List<RangeAggregation> aggregations;

    private MetricQuery(Expr expr, List<RangeAggregation> aggregations) {
        this.expr = expr;
        this.aggregations = aggregations;
    }

    /** Whether a range aggregation reads log lines after its evaluation time. */
    public boolean looksAhead() {
        return aggregations.stream().anyMatch(aggregation -> aggregation.offset() < 0);
    }

    Expr expr() {
        return expr;
    }

    List<RangeAggregation> aggregations() {
        return aggregations;
    }

    static String placeholder(int index) {
        return "__logql_" + index + "__";
    }

    /** The index of the range aggregation a selector stands for, -1 for any other name. */
    static int indexOf(String name) {
        Matcher matcher = PLACEHOLDER.matcher(name);
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    /** Throws {@link LogParseException}. */
    static MetricQuery parse(String query, List<LogToken> tokens, boolean dashboard) {
        List<RangeAggregation> aggregations = new ArrayList<>();
        StringBuilder rewritten = new StringBuilder();
        int copied = 0;
        for (int i = 0; i < tokens.size(); i++) {
            LogToken token = tokens.get(i);
            if (token.is("{")) {
                throw new LogParseException(query, token.start(), "a stream selector can only appear in a log query or inside a range"
                    + " aggregation such as count_over_time({...}[5m])");
            }
            if (token.kind() != LogToken.Kind.IDENTIFIER) {
                continue;
            }
            if (PLACEHOLDER.matcher(token.text()).matches()) {
                throw new LogParseException(query, token.start(), "reserved selector name");
            }
            if (!RangeAggregation.FUNCTIONS.containsKey(token.text()) || !tokens.get(i + 1).is("(")) {
                continue;
            }
            LogqlParser parser = new LogqlParser(query, tokens, i + 1, dashboard);
            rewritten.append(query, copied, token.start()).append(placeholder(aggregations.size()));
            aggregations.add(parser.rangeAggregation(token));
            i = parser.position() - 1;
            copied = tokens.get(i).end();
        }
        rewritten.append(query, copied, query.length());
        Expr expr;
        try {
            expr = PromqlParser.parse(rewritten.toString());
        } catch (ParseException e) {
            throw new LogParseException(aggregations.isEmpty() ? e.getMessage()
                : e.getMessage() + " (in the query with its range aggregations read as " + rewritten + ")");
        }
        if (expr.type() != ValueType.VECTOR && expr.type() != ValueType.SCALAR) {
            throw new LogParseException("a metric query must return numbers");
        }
        expr.walk(MetricQuery::validate);
        return new MetricQuery(expr, aggregations);
    }

    private static void validate(Expr node) {
        switch (node) {
            case Expr.Aggregate aggregate -> {
                Set<String> seen = new HashSet<>();
                for (String label : aggregate.grouping) {
                    if (!seen.add(label)) {
                        throw new LogParseException("duplicate grouping label " + GoStrings.quote(label));
                    }
                }
            }
            case Expr.VectorSelector selector -> {
                if (!PLACEHOLDER.matcher(selector.name).matches() || selector.matchers.size() != 1) {
                    throw new LogParseException(selector + " is not a LogQL expression; select logs with a range aggregation such as"
                        + " count_over_time({service_name=\"api\"}[5m])");
                }
                if (selector.originalOffset != 0 || selector.timestamp != null || selector.startOrEnd != null) {
                    throw new LogParseException("offset and @ go inside a range aggregation, as in count_over_time({...}[5m] offset 1h)");
                }
            }
            case Expr.MatrixSelector matrix -> throw new LogParseException(matrix + " is not a LogQL expression");
            case Expr.Subquery _ -> throw new LogParseException("subqueries are not supported in LogQL");
            default -> { }
        }
    }

    Context context() {
        Context context = new Context(aggregations.size());
        ExprPath.walk(expr, context::visit);
        return context;
    }

    /** What the PromQL around the range aggregations says about their series. */
    static final class Context {
        /** The labels it names. Metadata among them joins a series' labels. */
        private final Set<String> named = new HashSet<>();
        /** Per range aggregation the labels a sum right around it keeps, null without one: only those matter. */
        private final List<List<String>> summedBy = new ArrayList<>();

        private Context(int aggregations) {
            for (int i = 0; i < aggregations; i++) {
                summedBy.add(null);
            }
        }

        boolean names(String label) {
            return named.contains(label);
        }

        List<String> summedBy(int aggregation) {
            return summedBy.get(aggregation);
        }

        private void visit(Expr node, List<Expr> path) {
            switch (node) {
                case Expr.Aggregate aggregate -> named.addAll(aggregate.grouping);
                case Expr.Binary binary when binary.matching != null -> {
                    named.addAll(binary.matching.labels);
                    named.addAll(binary.matching.include);
                }
                case Expr.Call call -> {
                    String function = call.function.name();
                    for (int i = 0; i < call.args.size(); i++) {
                        boolean isSource = function.equals("label_replace") && i == 3 || function.equals("label_join") && i >= 3;
                        if (isSource && call.args.get(i) instanceof Expr.StringLiteral text) {
                            named.add(text.value);
                        }
                    }
                }
                case Expr.VectorSelector selector -> {
                    int i = path.size() - 1;
                    while (i >= 0 && path.get(i) instanceof Expr.Paren) {
                        i--;
                    }
                    if (i >= 0 && path.get(i) instanceof Expr.Aggregate sum && !sum.without
                        && sum.op == TokenType.SUM) {
                        summedBy.set(indexOf(selector.name), sum.grouping);
                    }
                }
                default -> { }
            }
        }
    }
}
