package com.tracewayapp.traceway.models.telemetry.histogram;

import com.tracewayapp.traceway.models.telemetry.histogram.Histogram.ExplicitPoint;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram.ExponentialPoint;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HistogramTest {
    private static void assertSame(Histogram expected, Histogram actual) {
        assertEquals(expected.count(), actual.count());
        assertEquals(expected.sum(), actual.sum());
        assertEquals(expected.min(), actual.min());
        assertEquals(expected.max(), actual.max());
    }

    @ParameterizedTest
    @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
    void aSumOrARangeThatIsNoNumberCountsAsNotSent(double odd) {
        List<Double> bounds = List.of(1.0, 4.0);
        List<Long> counts = List.of(1L, 2L, 0L);
        assertSame(Histogram.of(new ExplicitPoint(bounds, counts, null, null, null), 1),
                Histogram.of(new ExplicitPoint(bounds, counts, odd, null, odd), 1));
        assertSame(Histogram.of(new ExponentialPoint(3, null, null, null, 0, 0, counts), 1),
                Histogram.of(new ExponentialPoint(3, odd, 0.5, odd, 0, 0, counts), 1));
        assertSame(Histogram.of(new ExponentialPoint(3, 5.0, null, null, 0, 0, counts), 1),
                Histogram.of(new ExponentialPoint(3, 5.0, odd, 2.0, 0, 0, counts), 1));
    }
}
