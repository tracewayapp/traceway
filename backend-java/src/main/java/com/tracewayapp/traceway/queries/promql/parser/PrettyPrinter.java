package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.List;

/** Breaks an expression over lines wherever it does not fit into 100 characters. */
final class PrettyPrinter {
    private static final int MAX_LINE = 100;

    private PrettyPrinter() {}

    static String format(Expr expr) {
        return format(expr, 0);
    }

    private static String format(Expr expr, int level) {
        String indent = "  ".repeat(level);
        return switch (expr) {
            case Expr.StepInvariant e -> format(e.expr, level);
            case Expr.DurationExpr e -> duration(e);
            case Expr.Unary e -> indent + e.op + format(e.expr, level).strip();
            case Expr.Subquery e -> {
                String line = e.toString();
                if (fits(line)) {
                    yield line;
                }
                StringBuilder suffix = new StringBuilder();
                new Printer(suffix).subquerySuffix(e);
                yield format(e.expr, level) + suffix;
            }
            case Expr.Aggregate e -> {
                String line = e.toString();
                if (fits(line)) {
                    yield indent + line;
                }
                StringBuilder out = new StringBuilder(indent);
                new Printer(out).aggregation(e);
                out.append("(\n");
                if (e.op.isAggregatorWithParam()) {
                    out.append(format(e.param, level + 1)).append(",\n");
                }
                yield out.append(format(e.expr, level + 1)).append('\n').append(indent).append(')').toString();
            }
            case Expr.Binary e -> {
                String line = e.toString();
                if (fits(line)) {
                    yield indent + line;
                }
                StringBuilder out = new StringBuilder(format(e.left, level + 1));
                out.append('\n').append(indent).append(e.op);
                new Printer(out).matching(e);
                yield out.append('\n').append(format(e.right, level + 1)).toString();
            }
            case Expr.Call e -> {
                String line = e.toString();
                yield indent + (fits(line) ? line
                    : e.function.name() + "(\n" + list(e.args, level + 1) + "\n" + indent + ")");
            }
            case Expr.Paren e -> {
                String line = e.toString();
                yield indent + (fits(line) ? line : "(\n" + format(e.expr, level + 1) + "\n" + indent + ")");
            }
            case Expr.MatrixSelector e -> indent + e;
            case Expr.VectorSelector e -> indent + e;
            case Expr.NumberLiteral e -> indent + e;
            case Expr.StringLiteral e -> indent + e;
        };
    }

    private static boolean fits(String line) {
        return GoStrings.utf8Length(line) <= MAX_LINE;
    }

    private static String list(List<Expr> exprs, int level) {
        return String.join(",\n", exprs.stream().map(e -> format(e, level)).toList());
    }

    private static String duration(Expr.DurationExpr e) {
        String text;
        if (e.left == null) {
            text = (e.op == TokenType.ADD ? "" : e.op.toString()) + format(e.right, 0);
        } else {
            text = format(e.left, 0) + " " + e.op + " " + format(e.right, 0);
        }
        return e.wrapped ? "(" + text + ")" : text;
    }
}
