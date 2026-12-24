package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.PositionRange;

/** One evaluation of a function over the samples a range selector holds at that time. */
final class RangeCall {
    /** Computes one value from a range of samples. */
    @FunctionalInterface
    interface Function {
        void apply(RangeCall call);
    }

    final QueryContext query;
    private final Expr.Call call;
    final RangeArgument range;
    /** The other arguments in order. */
    final double[] scalars;
    /** Milliseconds. */
    long time;
    Labels metric;
    FloatPoints floats;
    HistogramPoints histograms;
    boolean hasResult;
    double value;
    FloatHistogram histogram;

    RangeCall(QueryContext query, Expr.Call call, RangeArgument range) {
        this.query = query;
        this.call = call;
        this.range = range;
        this.scalars = new double[call.args.size() - 1];
    }

    void emit(double result) {
        hasResult = true;
        value = result;
        histogram = null;
    }

    void emit(FloatHistogram result) {
        hasResult = true;
        value = 0;
        histogram = result;
    }

    long rangeStart() {
        return time - (range.range() + range.offset()) / 1_000_000;
    }

    long rangeEnd() {
        return time - range.offset() / 1_000_000;
    }

    double rangeSeconds() {
        return DurationMath.seconds(range.range());
    }

    /** The position of an argument for annotations. Prometheus loses that of a subquery when it evaluates it. */
    PositionRange position(int argument) {
        return position(call, argument);
    }

    static PositionRange position(Expr.Call call, int argument) {
        Expr arg = call.args.get(argument);
        return arg instanceof Expr.Subquery ? PositionRange.ZERO : arg.range();
    }

    void annotate(Annotation annotation) {
        query.annotations.add(annotation);
    }

    /** Reports a range that holds both kinds of samples; false when it does not. */
    boolean isMixed() {
        boolean mixed = !floats.isEmpty() && !histograms.isEmpty();
        if (mixed) {
            annotate(Annotation.mixedFloatsAndHistograms(metric.metricName(), position(0)));
        }
        return mixed;
    }

    /** Mentions that the histograms of a mixed range are left out. */
    void noteIgnoredHistograms() {
        if (!histograms.isEmpty()) {
            annotate(Annotation.histogramIgnoredInRange(metric.metricName(), position(0)));
        }
    }
}
