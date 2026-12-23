package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.List;

/** Checks the types of a parsed query: what operators and functions accept, and that selectors select something. */
final class Checker {
    private final PromqlParser parser;
    private final Lexer lexer;

    Checker(PromqlParser parser, Lexer lexer) {
        this.parser = parser;
        this.lexer = lexer;
    }

    ValueType check(Expr expr) {
        // The type of a binary expression depends on its operands, so it is taken before they are checked, as a failed
        // operand has none.
        ValueType type = expr.type();
        switch (expr) {
            case Expr.Aggregate e -> aggregate(e);
            case Expr.Binary e -> binary(e);
            case Expr.Call e -> call(e);
            case Expr.Paren e -> check(e.expr);
            case Expr.Unary e -> {
                ValueType operand = check(e.expr);
                if (operand != ValueType.SCALAR && operand != ValueType.VECTOR) {
                    parser.error(e.range(), "unary expression only allowed on expressions of type scalar or instant vector, got "
                        + GoStrings.quote(operand.documented()));
                }
            }
            case Expr.Subquery e -> {
                ValueType operand = check(e.expr);
                if (operand != ValueType.VECTOR) {
                    parser.error(e.range(), "subquery is only allowed on instant vector, got " + operand + " instead");
                }
            }
            case Expr.MatrixSelector e -> check(e.selector);
            case Expr.VectorSelector e -> selector(e);
            default -> { }
        }
        return type;
    }

    private void expect(Expr expr, ValueType wanted, String context) {
        ValueType type = check(expr);
        if (type != wanted) {
            parser.error(expr.range(), "expected type " + wanted.documented() + " in " + context + ", got " + type.documented());
        }
    }

    private void aggregate(Expr.Aggregate e) {
        expect(e.expr, ValueType.VECTOR, "aggregation expression");
        if (e.op == TokenType.COUNT_VALUES) {
            expect(e.param, ValueType.STRING, "aggregation parameter");
        } else if (e.op.isAggregatorWithParam()) {
            expect(e.param, ValueType.SCALAR, "aggregation parameter");
        }
    }

    /** The operator between its operands. */
    private PositionRange operator(Expr.Binary e) {
        int start = e.left.range().end();
        while (lexer.isSpaceAt(start)) {
            start++;
        }
        int end = e.right.range().start() - 1;
        while (lexer.isSpaceAt(end)) {
            end--;
        }
        return new PositionRange(start, end);
    }

    private void binary(Expr.Binary e) {
        ValueType left = check(e.left);
        ValueType right = check(e.right);
        VectorMatching matching = e.matching;
        if (e.returnBool && !e.op.isComparison()) {
            parser.error(operator(e), "bool modifier can only be used on comparison operators");
        }
        if (e.op.isComparison() && !e.returnBool && left == ValueType.SCALAR && right == ValueType.SCALAR) {
            parser.error(operator(e), "comparisons between scalars must use BOOL modifier");
        }
        if (e.op.isSetOperator() && matching.cardinality == VectorMatching.Cardinality.ONE_TO_ONE) {
            matching.cardinality = VectorMatching.Cardinality.MANY_TO_MANY;
        }
        if (matching.on) {
            for (String label : matching.labels) {
                if (matching.include.contains(label)) {
                    parser.error(operator(e), "label " + GoStrings.quote(label) + " must not occur in ON and GROUP clause at once");
                }
            }
        }
        if (left != ValueType.SCALAR && left != ValueType.VECTOR) {
            parser.error(e.left.range(), "binary expression must contain only scalar and instant vector types");
        }
        if (right != ValueType.SCALAR && right != ValueType.VECTOR) {
            parser.error(e.right.range(), "binary expression must contain only scalar and instant vector types");
        }
        boolean filled = matching.fillLeft != null || matching.fillRight != null;
        if (left != ValueType.VECTOR || right != ValueType.VECTOR) {
            if (!matching.labels.isEmpty()) {
                parser.error(e.range(), "vector matching only allowed between instant vectors");
            }
            if (filled) {
                parser.error(e.range(), "filling in missing series only allowed between instant vectors");
            }
            e.matching = null;
        } else if (e.op.isSetOperator()) {
            if (matching.cardinality != VectorMatching.Cardinality.MANY_TO_MANY) {
                parser.error(e.range(), "no grouping allowed for " + GoStrings.quote(e.op.toString()) + " operation");
            }
            if (filled) {
                parser.error(e.range(), "filling in missing series not allowed for set operators");
            }
        }
        if ((left == ValueType.SCALAR || right == ValueType.SCALAR) && e.op.isSetOperator()) {
            parser.error(e.range(), "set operator " + GoStrings.quote(e.op.toString()) + " not allowed in binary scalar expression");
        }
    }

    private void call(Expr.Call e) {
        Function function = e.function;
        List<ValueType> types = function.argTypes();
        String name = GoStrings.quote(function.name());
        int given = e.args.size();
        int least = types.size() - 1;
        if (function.variadic() == 0) {
            if (types.size() != given) {
                parser.error(e.range(), "expected " + types.size() + " argument(s) in call to " + name + ", got " + given);
            }
        } else if (least > given) {
            parser.error(e.range(), "expected at least " + least + " argument(s) in call to " + name + ", got " + given);
        } else if (function.variadic() > 0 && least + function.variadic() < given) {
            parser.error(e.range(), "expected at most " + (least + function.variadic()) + " argument(s) in call to " + name
                + ", got " + given);
        }
        if (function.name().equals("info") && given > 1) {
            infoSelector(e);
        }
        for (int i = 0; i < given; i++) {
            if (i >= types.size() && function.variadic() == 0) {
                break;
            }
            Expr arg = e.args.get(i);
            ValueType wanted = types.get(Math.min(i, types.size() - 1));
            ValueType type = check(arg);
            if (type != wanted) {
                parser.error(arg.range(), "expected type " + wanted.documented() + " in call to function " + name + ", got "
                    + type.documented());
            }
        }
    }

    /** The second argument of info only filters by labels; it may leave the metric open. */
    private void infoSelector(Expr.Call e) {
        Expr arg = e.args.get(1);
        if (arg.type() != ValueType.VECTOR) {
            parser.error(e.range(), "expected type instant vector in call to function \"info\", got " + arg.type().documented());
        }
        if (!(arg instanceof Expr.VectorSelector selector)) {
            parser.error(arg.range(), "expected label selectors only");
        } else if (!selector.name.isEmpty()) {
            parser.error(arg.range(), "expected label selectors only, got vector selector instead");
        } else {
            selector.mayMatchEverything = true;
        }
    }

    private void selector(Expr.VectorSelector e) {
        if (!e.name.isEmpty()) {
            for (Matcher m : e.matchers.subList(0, e.matchers.size() - 1)) {
                if (m.name().equals(Labels.METRIC_NAME)) {
                    parser.error(e.range(), "metric name must not be set twice: " + GoStrings.quote(e.name) + " or "
                        + GoStrings.quote(m.value()));
                }
            }
            return;
        }
        if (!e.mayMatchEverything && e.matchers.stream().allMatch(m -> m.matches(""))) {
            parser.error(e.range(), "vector selector must contain at least one non-empty matcher");
        }
    }
}
