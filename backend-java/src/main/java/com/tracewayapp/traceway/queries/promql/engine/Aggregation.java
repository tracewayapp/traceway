package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.HistogramException;
import com.tracewayapp.traceway.queries.promql.histogram.Kahan;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.parser.PositionRange;
import com.tracewayapp.traceway.queries.promql.parser.TokenType;
import java.util.Arrays;

/** What an aggregation operator makes of the samples of one group at one time. */
abstract class Aggregation {
    double value;
    FloatHistogram histogram;
    /** Whether the metric name of any sample goes away. */
    boolean dropName;

    final void see(Sample sample) {
        dropName |= sample.dropName();
    }

    abstract void add(Sample sample);

    /** Computes {@link #value} or {@link #histogram}; false when the group has no result. */
    abstract boolean finish();

    static Aggregation of(TokenType op, double param, Annotations annotations, PositionRange position) {
        return switch (op) {
            case SUM -> new Sum(annotations, position);
            case AVG -> new Average(annotations, position);
            case COUNT -> new Count();
            case GROUP -> new Group();
            case MIN, MAX -> new Extreme(op, annotations, position);
            case STDVAR, STDDEV -> new Deviation(op, annotations, position);
            case QUANTILE -> new Quantile(op, param, annotations, position);
            default -> throw new IllegalStateException("expected aggregation operator but got " + op);
        };
    }

    private static final class Count extends Aggregation {
        @Override
        void add(Sample sample) {
            see(sample);
            value++;
        }

        @Override
        boolean finish() {
            return true;
        }
    }

    private static final class Group extends Aggregation {
        @Override
        void add(Sample sample) {
            see(sample);
            value = 1;
        }

        @Override
        boolean finish() {
            return true;
        }
    }

    /** An aggregation of floats that skips histograms. */
    private abstract static class OfFloats extends Aggregation {
        private final TokenType op;
        private final Annotations annotations;
        private final PositionRange position;
        int count;

        OfFloats(TokenType op, Annotations annotations, PositionRange position) {
            this.op = op;
            this.annotations = annotations;
            this.position = position;
        }

        @Override
        final void add(Sample sample) {
            if (sample.histogram() != null) {
                annotations.add(Annotation.histogramIgnoredInAggregation(op.toString(), position));
                dropName |= count > 0 && sample.dropName();
                return;
            }
            see(sample);
            count++;
            add(sample.value());
        }

        abstract void add(double v);

        @Override
        boolean finish() {
            return count > 0;
        }
    }

    private static final class Extreme extends OfFloats {
        private final boolean max;

        Extreme(TokenType op, Annotations annotations, PositionRange position) {
            super(op, annotations, position);
            max = op == TokenType.MAX;
        }

        @Override
        void add(double v) {
            if (count == 1 || Double.isNaN(value) || (max ? value < v : value > v)) {
                value = v;
            }
        }
    }

    private static final class Deviation extends OfFloats {
        private final boolean root;
        private double mean;

        Deviation(TokenType op, Annotations annotations, PositionRange position) {
            super(op, annotations, position);
            root = op == TokenType.STDDEV;
        }

        @Override
        void add(double v) {
            if (count == 1) {
                mean = v;
                value = Double.isNaN(v) || Double.isInfinite(v) ? Double.NaN : 0;
                return;
            }
            double delta = v - mean;
            mean += delta / count;
            value += delta * (v - mean);
        }

        @Override
        boolean finish() {
            value /= Math.max(count, 1);
            if (root) {
                value = Math.sqrt(value);
            }
            return count > 0;
        }
    }

    private static final class Quantile extends OfFloats {
        private final double q;
        private double[] values = new double[8];

        Quantile(TokenType op, double q, Annotations annotations, PositionRange position) {
            super(op, annotations, position);
            this.q = q;
        }

        @Override
        void add(double v) {
            if (count > values.length) {
                values = Arrays.copyOf(values, values.length * 2);
            }
            values[count - 1] = v;
        }

        @Override
        boolean finish() {
            value = Quantiles.of(q, values, count);
            return count > 0;
        }
    }

    /** An aggregation of floats or of histograms, but not of both. */
    private abstract static class Total extends Aggregation {
        final Annotations annotations;
        final PositionRange position;
        final Kahan sum = new Kahan();
        FloatHistogram histogramSum;
        FloatHistogram compensation;
        int count;
        private boolean floats;
        private boolean histograms;
        private boolean incompatible;
        private final ResetHints hints = new ResetHints();

        Total(Annotations annotations, PositionRange position) {
            this.annotations = annotations;
            this.position = position;
        }

        @Override
        final void add(Sample sample) {
            if (incompatible) {
                return;
            }
            see(sample);
            count++;
            FloatHistogram h = sample.histogram();
            if (h == null) {
                floats = true;
                add(sample.value());
                return;
            }
            histograms = true;
            if (count > 1 && histogramSum == null) {
                // The group began with a float, so it has no result anyway.
                return;
            }
            hints.see(h);
            if (count == 1) {
                histogramSum = h.copy();
                return;
            }
            try {
                if (add(h)) {
                    annotations.add(Annotation.reconciledBounds(Annotation.Operation.AGGREGATION, position));
                }
            } catch (HistogramException e) {
                if (!e.incompatibleSchema()) {
                    throw e;
                }
                annotations.add(Annotation.mixedBucketSchemas(sample.metric().metricName(), position));
                incompatible = true;
            }
        }

        abstract void add(double v);

        /** Returns whether custom bounds had to be reconciled. */
        abstract boolean add(FloatHistogram h);

        @Override
        final boolean finish() {
            if (floats && histograms) {
                annotations.add(Annotation.mixedAggregation(position));
                return false;
            }
            if (incompatible) {
                return false;
            }
            if (histograms) {
                histogram = total().compact(0);
            } else {
                value = floatTotal();
            }
            if (hints.collide()) {
                annotations.add(Annotation.resetCollision(Annotation.Operation.AGGREGATION, position));
            }
            return true;
        }

        abstract FloatHistogram total();

        abstract double floatTotal();
    }

    private static final class Sum extends Total {
        Sum(Annotations annotations, PositionRange position) {
            super(annotations, position);
        }

        @Override
        void add(double v) {
            if (count == 1) {
                sum.sum = v;
            } else {
                sum.add(v);
            }
        }

        @Override
        boolean add(FloatHistogram h) {
            FloatHistogram.AddResult result = histogramSum.kahanAdd(h, compensation);
            compensation = result.compensation();
            return result.boundsReconciled();
        }

        @Override
        FloatHistogram total() {
            if (compensation != null) {
                histogramSum.add(compensation);
            }
            return histogramSum;
        }

        @Override
        double floatTotal() {
            return sum.total();
        }
    }

    private static final class Average extends Total {
        private final HistogramMean histogramMean = new HistogramMean();
        private FloatMean mean;

        Average(Annotations annotations, PositionRange position) {
            super(annotations, position);
        }

        @Override
        void add(double v) {
            if (mean == null) {
                mean = new FloatMean();
            }
            mean.add(v, count);
        }

        @Override
        boolean add(FloatHistogram h) {
            if (count == 2) {
                histogramMean.start(histogramSum);
            }
            return histogramMean.add(h, count);
        }

        @Override
        FloatHistogram total() {
            if (count == 1) {
                histogramMean.start(histogramSum);
            }
            return histogramMean.result(count);
        }

        @Override
        double floatTotal() {
            return mean.result(count);
        }
    }

    /** Whether histograms that claim a counter reset meet others that rule it out. */
    static final class ResetHints {
        private boolean reset;
        private boolean notReset;

        void see(FloatHistogram h) {
            reset |= h.hint() == ResetHint.RESET;
            notReset |= h.hint() == ResetHint.NOT_RESET;
        }

        boolean collide() {
            return reset && notReset;
        }
    }

    /** A mean that sums up until the sum overflows and then goes on incrementally. */
    static final class FloatMean {
        private Kahan sum;
        private Kahan mean;

        /** {@code count} includes this value. */
        void add(double v, double count) {
            if (sum == null) {
                sum = new Kahan(v, 0);
                return;
            }
            if (mean == null) {
                Kahan next = new Kahan(sum.sum, sum.compensation).add(v);
                if (!Double.isInfinite(next.sum)) {
                    sum = next;
                    return;
                }
                mean = new Kahan(sum.sum / (count - 1), sum.compensation / (count - 1));
            }
            double q = (count - 1) / count;
            mean = new Kahan(q * mean.sum, q * mean.compensation).add(v / count);
        }

        double result(double count) {
            return mean != null ? mean.total() : sum.sum / count + sum.compensation / count;
        }
    }

    /** The mean of histograms, like {@link FloatMean}. */
    static final class HistogramMean {
        private FloatHistogram sum;
        private FloatHistogram mean;
        private FloatHistogram compensation;

        void start(FloatHistogram first) {
            sum = first;
        }

        /** Returns whether custom bounds had to be reconciled; {@code count} includes this histogram. */
        boolean add(FloatHistogram h, double count) {
            boolean reconciled = false;
            if (mean == null) {
                FloatHistogram nextSum = sum.copy();
                FloatHistogram.AddResult result = nextSum.kahanAdd(h, compensation == null ? null : compensation.copy());
                reconciled = result.boundsReconciled();
                if (!nextSum.hasOverflow()) {
                    sum = nextSum;
                    compensation = result.compensation();
                    return reconciled;
                }
                mean = sum.copy().divide(count - 1);
                if (compensation != null) {
                    compensation.divide(count - 1);
                }
            }
            double q = (count - 1) / count;
            if (compensation != null) {
                compensation.multiply(q);
            }
            FloatHistogram.AddResult result = mean.multiply(q).kahanAdd(h.copy().divide(count), compensation);
            compensation = result.compensation();
            return reconciled | result.boundsReconciled();
        }

        FloatHistogram result(double count) {
            FloatHistogram result = mean != null ? mean : sum.divide(count);
            if (compensation != null) {
                result.add(mean != null ? compensation : compensation.divide(count));
            }
            return result;
        }
    }
}
