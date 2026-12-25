package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.histogram.Bucket;
import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.histogram.Kahan;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.query.promql.parser.PositionRange;
import com.tracewayapp.traceway.util.FloatText;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import java.util.function.UnaryOperator;

/** The functions of histograms, native ones and classic ones made of {@code le} series. */
final class HistogramFunctions {
    private HistogramFunctions() {}

    /** A function of each native histogram; floats have no result. */
    static Step.Operation ofEach(ToDoubleFunction<FloatHistogram> function) {
        return step -> {
            for (Sample sample : step.vector(0)) {
                if (sample.histogram() != null) {
                    step.emitUnnamed(sample.metric(), function.applyAsDouble(sample.histogram()));
                }
            }
        };
    }

    /** The variance estimated from the middle of each bucket. */
    static double variance(FloatHistogram h) {
        double mean = h.sum() / h.count();
        Kahan variance = new Kahan();
        for (Bucket bucket : h.all()) {
            if (bucket.count() == 0) {
                continue;
            }
            double value;
            if (h.usesCustomBuckets()) {
                value = (bucket.upper() + bucket.lower()) / 2.0;
            } else if (bucket.lower() <= 0 && bucket.upper() >= 0) {
                value = 0;
            } else {
                value = Math.sqrt(bucket.upper() * bucket.lower());
                value = bucket.upper() < 0 ? -value : value;
            }
            double delta = value - mean;
            variance.add(bucket.count() * delta * delta);
        }
        return variance.total() / h.count();
    }

    /** The histograms in a vector. */
    private record Histograms(List<Sample> natives, List<ClassicHistogram> classics) {
        static Histograms of(Step step, int operand) {
            PositionRange position = step.arguments.get(operand).range();
            Map<Labels, ClassicHistogram> classics = new LinkedHashMap<>();
            List<Sample> natives = new ArrayList<>();
            for (Sample sample : step.vector(operand)) {
                if (sample.histogram() != null) {
                    natives.add(sample);
                    continue;
                }
                String label = sample.metric().get(Labels.BUCKET);
                Double bound = FloatText.tryParse(label);
                if (bound == null || bound.isNaN()) {
                    step.annotations.add(Annotation.badBucketLabel(step.query.nameForAnnotation(sample.metric()), label, position));
                    continue;
                }
                Labels metric = new LabelsBuilder(sample.metric()).delete(Labels.BUCKET).build();
                classics.computeIfAbsent(metric, ClassicHistogram::new).add(bound, sample.value());
            }
            natives.removeIf(sample -> {
                // Nothing says which of the two is meant.
                boolean both = classics.remove(sample.metric()) != null;
                if (both) {
                    step.annotations.add(
                        Annotation.mixedClassicAndNative(step.query.nameForAnnotation(sample.metric()), position));
                }
                return both;
            });
            return new Histograms(natives, List.copyOf(classics.values()));
        }

        void emitQuantiles(Step step, double q, PositionRange position, UnaryOperator<Labels> labels) {
            for (Sample sample : natives) {
                double value = BucketQuantiles.quantile(
                    q, sample.histogram(), step.query.nameForAnnotation(sample.metric()), position, step.annotations);
                step.emitUnnamed(labels.apply(sample.metric()), value);
            }
            for (ClassicHistogram classic : classics) {
                double value = classic.quantile(q);
                if (classic.forcedMonotonic) {
                    step.annotations.add(Annotation.forcedMonotonicity(step.query.nameForAnnotation(classic.metric), position,
                        step.time, classic.minForced, classic.maxForced, classic.maxDifference));
                }
                step.emitUnnamed(labels.apply(classic.metric), value);
            }
        }
    }

    private static void checkQuantile(Step step, int operand) {
        double q = step.scalar(operand);
        if (!(q >= 0 && q <= 1)) {
            step.annotations.add(Annotation.invalidQuantile(q, step.arguments.get(operand).range()));
        }
    }

    public static void quantile(Step step) {
        checkQuantile(step, 0);
        Histograms.of(step, 1).emitQuantiles(step, step.scalar(0), step.arguments.get(1).range(), labels -> labels);
    }

    public static void quantiles(Step step) {
        String name = step.string(1);
        for (int i = 2; i < step.operands.size(); i++) {
            checkQuantile(step, i);
        }
        Histograms histograms = Histograms.of(step, 0);
        for (int i = 2; i < step.operands.size(); i++) {
            double q = step.scalar(i);
            String value = openMetrics(q);
            histograms.emitQuantiles(step, q, step.arguments.get(0).range(),
                labels -> new LabelsBuilder(step.query.unnamed(labels)).set(name, value).build());
        }
    }

    /** A number as OpenMetrics writes it, always with a fraction or an exponent. */
    static String openMetrics(double value) {
        String text = FloatText.g(value);
        return Double.isNaN(value) || Double.isInfinite(value) || text.contains(".") || text.contains("e") ? text : text + ".0";
    }

    public static void fraction(Step step) {
        double lower = step.scalar(0);
        double upper = step.scalar(1);
        PositionRange position = step.arguments.get(2).range();
        Histograms histograms = Histograms.of(step, 2);
        for (Sample sample : histograms.natives) {
            step.emitUnnamed(sample.metric(), BucketQuantiles.fraction(
                lower, upper, sample.histogram(), step.query.nameForAnnotation(sample.metric()), position, step.annotations));
        }
        for (ClassicHistogram classic : histograms.classics) {
            step.emitUnnamed(classic.metric, classic.fraction(lower, upper));
        }
    }
}
