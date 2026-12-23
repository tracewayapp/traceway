package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.HistogramException;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.parser.PositionRange;

/** Arithmetic on the histograms of one series that reports what it notices as annotations. */
final class HistogramMath {
    private final Annotations annotations;
    private final String metric;
    private final PositionRange position;

    HistogramMath(Annotations annotations, String metric, PositionRange position) {
        this.annotations = annotations;
        this.metric = metric;
        this.position = position;
    }

    void noteNotCounter() {
        annotations.add(Annotation.histogramNotCounter(metric, position));
    }

    void noteNotGauge() {
        annotations.add(Annotation.histogramNotGauge(metric, position));
    }

    void noteMixedSchemas() {
        annotations.add(Annotation.mixedBucketSchemas(metric, position));
    }

    /** Adds to the first histogram; false when the schemas do not mix. */
    boolean add(FloatHistogram base, FloatHistogram other) {
        return combine(base, other, false);
    }

    boolean subtract(FloatHistogram base, FloatHistogram other) {
        return combine(base, other, true);
    }

    private boolean combine(FloatHistogram base, FloatHistogram other, boolean negative) {
        try {
            FloatHistogram.AddResult result = negative ? base.subtract(other) : base.add(other);
            if (result.boundsReconciled()) {
                annotations.add(Annotation.reconciledBounds(
                    negative ? Annotation.Operation.SUBTRACTION : Annotation.Operation.ADDITION, position));
            }
            return true;
        } catch (HistogramException e) {
            if (!e.incompatibleSchema()) {
                throw e;
            }
            noteMixedSchemas();
            return false;
        }
    }

    /** The histogram between two others at a time, null when their schemas do not mix. */
    FloatHistogram interpolate(FloatHistogram h1, long t1, FloatHistogram h2, long t2, long t, boolean counter) {
        if (t == t1) {
            return h1.copy();
        }
        if (t == t2) {
            return h2.copy();
        }
        double fraction = (double) (t - t1) / (t2 - t1);
        if (counter && h2.detectReset(h1)) {
            return h2.copy().multiply(fraction);
        }
        FloatHistogram result = h2.copy();
        if (!subtract(result, h1)) {
            return null;
        }
        result.multiply(fraction);
        return add(result, h1) ? result : null;
    }

    /** Whether the histograms can be combined, all exponential or all custom. */
    boolean validate(HistogramPoints points, boolean counter) {
        boolean custom = points.value(0).usesCustomBuckets();
        for (int i = 0; i < points.size(); i++) {
            FloatHistogram h = points.value(i);
            if (h.usesCustomBuckets() != custom) {
                noteMixedSchemas();
                return false;
            }
            if (counter && h.hint() == ResetHint.GAUGE) {
                noteNotCounter();
            }
        }
        return true;
    }
}
