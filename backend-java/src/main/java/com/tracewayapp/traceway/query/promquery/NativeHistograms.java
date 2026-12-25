package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.histogram.ResetHint;
import com.tracewayapp.traceway.query.promql.histogram.Span;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Stored histograms as those of Prometheus: the stored scale is schema 3 of the native format, bucket for bucket. */
final class NativeHistograms {
    private NativeHistograms() {}

    static FloatHistogram of(Histogram histogram) {
        List<Span> spans = new ArrayList<>();
        double[] buckets = new double[histogram.buckets().size()];
        int n = 0;
        int previous = 0;
        for (Map.Entry<Integer, Double> bucket : histogram.buckets().entrySet()) {
            if (bucket.getValue() == 0) {
                continue;
            }
            // Stored bucket i holds (2^(i/8), 2^((i+1)/8)], which is native bucket i+1.
            int index = bucket.getKey() + 1;
            if (n > 0 && index == previous + 1) {
                Span last = spans.removeLast();
                spans.add(new Span(last.offset(), last.length() + 1));
            } else {
                spans.add(new Span(n == 0 ? index : index - previous - 1, 1));
            }
            buckets[n++] = bucket.getValue();
            previous = index;
        }
        return new FloatHistogram(ResetHint.UNKNOWN, Histogram.SCALE, Histogram.ZERO_THRESHOLD, histogram.zero(),
            histogram.count(), histogram.sum(), spans.toArray(Span[]::new), Arrays.copyOf(buckets, n), null, null, null);
    }
}
