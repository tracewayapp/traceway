package com.tracewayapp.traceway.query.promql.parser;

import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.util.FloatText;
import com.tracewayapp.traceway.util.PortableMath;
import java.util.ArrayList;
import java.util.List;

/** Writes an expression as canonical PromQL on one line. */
final class Printer {
    private final StringBuilder out;

    Printer(StringBuilder out) {
        this.out = out;
    }

    public void print(Expr expr) {
        switch (expr) {
            case Expr.Aggregate e -> aggregate(e);
            case Expr.Binary e -> {
                print(e.left);
                out.append(' ').append(e.op);
                matching(e);
                out.append(' ');
                print(e.right);
            }
            case Expr.DurationExpr e -> duration(e);
            case Expr.Call e -> {
                out.append(e.function.name()).append('(');
                list(e.args);
                out.append(')');
            }
            case Expr.MatrixSelector e -> matrix(e);
            case Expr.Subquery e -> {
                print(e.expr);
                subquerySuffix(e);
            }
            case Expr.NumberLiteral e -> out.append(number(e));
            case Expr.StringLiteral e -> out.append(ByteText.quote(e.value));
            case Expr.Paren e -> {
                out.append('(');
                print(e.expr);
                out.append(')');
            }
            case Expr.Unary e -> {
                out.append(e.op);
                print(e.expr);
            }
            case Expr.StepInvariant e -> print(e.expr);
            case Expr.VectorSelector e -> {
                selector(e);
                at(e.timestamp, e.startOrEnd);
                extended(e);
                offset(e.originalOffset, e.originalOffsetExpr);
            }
        }
    }

    private void list(List<Expr> exprs) {
        for (int i = 0; i < exprs.size(); i++) {
            if (i > 0) {
                out.append(", ");
            }
            print(exprs.get(i));
        }
    }

    private void aggregate(Expr.Aggregate e) {
        aggregation(e);
        out.append('(');
        if (e.op.isAggregatorWithParam() && e.param != null) {
            print(e.param);
            if (e.expr != null) {
                out.append(", ");
            }
        }
        if (e.expr != null) {
            print(e.expr);
        }
        out.append(')');
    }

    /** The operator with its grouping, {@code sum by (job) }. */
    void aggregation(Expr.Aggregate e) {
        out.append(e.op);
        if (e.without || !e.grouping.isEmpty()) {
            out.append(e.without ? " without (" : " by (");
            labels(e.grouping);
            out.append(") ");
        }
    }

    private void labels(List<String> names) {
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                out.append(", ");
            }
            String name = names.get(i);
            out.append(Labels.isLegacyName(name) ? name : ByteText.quote(name));
        }
    }

    /** {@code  bool on (job) group_left (team)}, with a leading space for each part. */
    void matching(Expr.Binary e) {
        if (e.returnBool) {
            out.append(" bool");
        }
        VectorMatching m = e.matching;
        if (m == null) {
            return;
        }
        boolean left = m.cardinality == VectorMatching.Cardinality.MANY_TO_ONE;
        boolean grouped = left || m.cardinality == VectorMatching.Cardinality.ONE_TO_MANY;
        if (!m.labels.isEmpty() || m.on || grouped) {
            out.append(m.on ? " on (" : " ignoring (");
            labels(m.labels);
            out.append(')');
        }
        if (grouped) {
            out.append(left ? " group_left (" : " group_right (");
            labels(m.include);
            out.append(')');
        }
        if (m.fillLeft != null && m.fillRight != null && m.fillLeft.doubleValue() == m.fillRight.doubleValue()) {
            out.append(" fill (").append(FloatText.g(m.fillLeft)).append(')');
            return;
        }
        if (m.fillLeft != null) {
            out.append(" fill_left (").append(FloatText.g(m.fillLeft)).append(')');
        }
        if (m.fillRight != null) {
            out.append(" fill_right (").append(FloatText.g(m.fillRight)).append(')');
        }
    }

    private void duration(Expr.DurationExpr e) {
        if (e.wrapped) {
            out.append('(');
        }
        switch (e.op) {
            case STEP, RANGE -> out.append(e.op).append("()");
            case MIN_OF, MAX_OF -> {
                out.append(e.op).append('(');
                print(e.left);
                out.append(", ");
                print(e.right);
                out.append(')');
            }
            default -> {
                if (e.left != null) {
                    print(e.left);
                    out.append(' ').append(e.op).append(' ');
                } else if (e.op == TokenType.SUB) {
                    out.append('-');
                }
                print(e.right);
            }
        }
        if (e.wrapped) {
            out.append(')');
        }
    }

    private void matrix(Expr.MatrixSelector e) {
        Expr.VectorSelector vector = e.vector();
        if (vector == null) {
            print(e.selector);
        } else {
            selector(vector);
        }
        out.append('[');
        durationOr(e.range, e.rangeExpr);
        out.append(']');
        if (vector != null) {
            extended(vector);
            at(vector.timestamp, vector.startOrEnd);
            offset(vector.originalOffset, vector.originalOffsetExpr);
        }
    }

    private void durationOr(long nanos, Expr.DurationExpr expr) {
        if (expr != null) {
            duration(expr);
        } else {
            out.append(QueryDuration.formatPrometheus(nanos));
        }
    }

    /** {@code [1h:1m] @ 100 offset 5m}. */
    void subquerySuffix(Expr.Subquery e) {
        out.append('[');
        durationOr(e.range, e.rangeExpr);
        out.append(':');
        if (e.stepExpr != null || e.step != 0) {
            durationOr(e.step, e.stepExpr);
        }
        out.append(']');
        at(e.timestamp, e.startOrEnd);
        offset(e.originalOffset, e.originalOffsetExpr);
    }

    private void selector(Expr.VectorSelector e) {
        List<String> matchers = new ArrayList<>(e.matchers.size());
        for (Matcher m : e.matchers) {
            boolean isName = m.type() == Matcher.Type.EQUAL && m.name().equals(Labels.METRIC_NAME)
                && m.value().equals(e.name) && !m.value().isEmpty();
            if (!isName) {
                matchers.add(m.toString());
            }
        }
        out.append(e.name);
        if (!matchers.isEmpty()) {
            matchers.sort(ByteText::compare);
            out.append('{').append(String.join(",", matchers)).append('}');
        }
    }

    private void extended(Expr.VectorSelector e) {
        if (e.anchored) {
            out.append(" anchored");
        } else if (e.smoothed) {
            out.append(" smoothed");
        }
    }

    private void at(Long timestamp, TokenType startOrEnd) {
        if (timestamp != null) {
            out.append(" @ ").append(FloatText.f(timestamp / 1000.0, 3));
        } else if (startOrEnd != null) {
            out.append(" @ ").append(startOrEnd).append("()");
        }
    }

    private void offset(long nanos, Expr.DurationExpr expr) {
        if (expr != null) {
            out.append(" offset ");
            duration(expr);
        } else if (nanos != 0) {
            out.append(nanos > 0 ? " offset " : " offset -").append(QueryDuration.formatPrometheus(Math.abs(nanos)));
        }
    }

    static String number(Expr.NumberLiteral e) {
        if (!e.duration) {
            return FloatText.f(e.value);
        }
        return (e.value < 0 ? "-" : "") + QueryDuration.formatPrometheus(PortableMath.toLong(Math.abs(e.value) * 1e9));
    }
}
