package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.HistogramException;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.PositionRange;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;
import com.tracewayapp.traceway.queries.text.GoMath;

/** A binary operator applied to single values. */
final class BinaryOperation {
    final TokenType op;
    final boolean returnBool;
    private final PositionRange position;

    /** The outcome for a pair; {@code keep} is what a comparison decides, {@code failed} pairs have no result. */
    double value;
    FloatHistogram histogram;
    boolean keep;
    boolean failed;
    /** What the last pair with a remark had to say; earlier ones in the same step are dropped, as in Prometheus. */
    Annotation remark;

    BinaryOperation(Expr.Binary expr) {
        this.op = expr.op;
        this.returnBool = expr.returnBool;
        this.position = expr.range();
    }

    /** Whether the result is another quantity than the operands, so their metric name goes. */
    boolean changesMetric() {
        return switch (op) {
            case ADD, SUB, DIV, MUL, POW, MOD, ATAN2 -> true;
            default -> false;
        };
    }

    static double scalars(TokenType op, double left, double right) {
        return switch (op) {
            case ADD, SUB, MUL, DIV, POW, MOD, ATAN2 -> arithmetic(op, left, right);
            default -> compare(op, left, right) ? 1 : 0;
        };
    }

    private static double arithmetic(TokenType op, double left, double right) {
        return switch (op) {
            case ADD -> left + right;
            case SUB -> left - right;
            case MUL -> left * right;
            case DIV -> left / right;
            case POW -> GoMath.pow(left, right);
            case MOD -> GoMath.mod(left, right);
            case ATAN2 -> GoMath.atan2(left, right);
            default -> throw new IllegalStateException("operator " + op + " not allowed for arithmetic");
        };
    }

    private static boolean compare(TokenType op, double left, double right) {
        return switch (op) {
            case EQLC -> left == right;
            case NEQ -> left != right;
            case GTR -> left > right;
            case LSS -> left < right;
            case GTE -> left >= right;
            case LTE -> left <= right;
            default -> throw new IllegalStateException("operator " + op + " not allowed for comparisons");
        };
    }

    void apply(double left, FloatHistogram leftHistogram, double right, FloatHistogram rightHistogram) {
        value = 0;
        histogram = null;
        keep = true;
        failed = false;
        try {
            if (leftHistogram == null && rightHistogram == null) {
                floats(left, right);
            } else if (leftHistogram == null) {
                if (op == TokenType.MUL) {
                    histogram = rightHistogram.copy().multiply(left).compact(0);
                } else {
                    incompatible("float", "histogram");
                }
            } else if (rightHistogram == null) {
                scale(leftHistogram, right);
            } else {
                histograms(leftHistogram, rightHistogram);
            }
        } catch (HistogramException e) {
            if (!e.incompatibleSchema()) {
                throw e;
            }
            fail(Annotation.incompatibleBuckets(op.toString(), position));
        }
    }

    private void floats(double left, double right) {
        if (op.isComparison()) {
            value = left;
            keep = compare(op, left, right);
        } else if (op == TokenType.TRIM_LOWER || op == TokenType.TRIM_UPPER) {
            incompatible("float", "float");
        } else {
            value = arithmetic(op, left, right);
        }
    }

    private void scale(FloatHistogram left, double right) {
        switch (op) {
            case MUL -> histogram = left.copy().multiply(right).compact(0);
            case DIV -> histogram = left.copy().divide(right).compact(0);
            case TRIM_UPPER -> histogram = left.copy().trim(right, true);
            case TRIM_LOWER -> histogram = left.copy().trim(right, false);
            default -> incompatible("histogram", "float");
        }
    }

    private void histograms(FloatHistogram left, FloatHistogram right) {
        switch (op) {
            case ADD, SUB -> {
                boolean subtract = op == TokenType.SUB;
                Annotation.Operation operation = subtract ? Annotation.Operation.SUBTRACTION : Annotation.Operation.ADDITION;
                histogram = left.copy();
                FloatHistogram.AddResult result = subtract ? histogram.subtract(right) : histogram.add(right);
                if (subtract) {
                    histogram.setHint(ResetHint.GAUGE);
                }
                if (result.resetCollision()) {
                    // Prometheus reports this as an error of the pair, which then has no result.
                    fail(Annotation.resetCollision(operation, position));
                    return;
                }
                if (result.boundsReconciled()) {
                    remark = Annotation.reconciledBounds(operation, position);
                }
                histogram = histogram.compact(0);
            }
            case EQLC, NEQ -> {
                histogram = left;
                keep = left.sameAs(right) == (op == TokenType.EQLC);
            }
            default -> incompatible("histogram", "histogram");
        }
    }

    private void incompatible(String left, String right) {
        fail(Annotation.incompatibleTypes(left, op.toString(), right, position));
    }

    private void fail(Annotation reason) {
        remark = reason;
        failed = true;
    }

    /** Reports the remark of a finished step. */
    void report(Annotations annotations) {
        if (remark != null) {
            annotations.add(remark);
            remark = null;
        }
    }

    /** A vector and a scalar; {@code swapped} when the scalar is on the left. */
    void applyScalar(Step step, int vectorOperand, int scalarOperand, boolean swapped) {
        double scalar = step.scalar(scalarOperand);
        for (Sample sample : step.vector(vectorOperand)) {
            if (swapped) {
                apply(scalar, null, sample.value(), sample.histogram());
            } else {
                apply(sample.value(), sample.histogram(), scalar, null);
            }
            if (failed) {
                continue;
            }
            if (swapped && op.isComparison()) {
                value = sample.value();
                histogram = sample.histogram();
            }
            if (returnBool) {
                value = keep ? 1 : 0;
            } else if (!keep) {
                continue;
            }
            boolean unnamed = changesMetric() || returnBool;
            Labels metric = unnamed ? step.query.unnamed(sample.metric()) : sample.metric();
            step.out.add(new Sample(metric, step.time, value, histogram, sample.dropName() || unnamed));
        }
        report(step.annotations);
    }
}
