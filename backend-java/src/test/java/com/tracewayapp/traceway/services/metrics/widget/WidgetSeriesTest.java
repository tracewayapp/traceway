package com.tracewayapp.traceway.services.metrics.widget;

import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.query.promql.engine.FloatPoints;
import com.tracewayapp.traceway.query.promql.engine.QueryValue;
import com.tracewayapp.traceway.query.promql.engine.Sample;
import com.tracewayapp.traceway.query.promql.engine.Series;
import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.histogram.ResetHint;
import com.tracewayapp.traceway.query.promql.histogram.Span;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WidgetSeriesTest {
    private static final Instant T0 = Instant.ofEpochSecond(1_700_000_000);

    private static WidgetResult shown(QueryValue value, boolean hideQueryText) {
        return WidgetSeries.of(value, false, hideQueryText, UnaryOperator.identity());
    }

    private static Sample sample(double value, String... labels) {
        return new Sample(Labels.of(labels), T0.toEpochMilli(), value, null, false);
    }

    private static QueryValue.Vector vector(Sample... samples) {
        return new QueryValue.Vector(List.of(samples));
    }

    @Test
    void namesSeriesByTheirLabels() {
        WidgetResult result = shown(vector(sample(1, "host.name", "a", "room", "x"), sample(2)), false);
        assertEquals(Set.of("__all__", "{\"host.name\"=\"a\", room=\"x\"}"), result.series().keySet());
        assertEquals(List.of(new TimePoint(T0, 2)), result.series().get("__all__"));
    }

    /** JSON has no number for them. */
    @Test
    void leavesOutValuesThatAreNoNumbers() {
        FloatPoints points = new FloatPoints(new long[] {0, 1000, 2000}, new double[] {1, Double.NaN, Double.POSITIVE_INFINITY}, null);
        QueryValue matrix = new QueryValue.Matrix(List.of(new Series(Labels.EMPTY, false, points, null)));
        assertEquals(List.of(new TimePoint(Instant.EPOCH, 1)), shown(matrix, false).series().get("__all__"));
        assertTrue(shown(new QueryValue.Scalar(0, Double.NaN), false).series().isEmpty());
    }

    /** A label that every series shares may come from a matcher of the hidden query. */
    @Test
    void aHiddenQueryShowsOnlyTheLabelsThatDiffer() {
        QueryValue value = vector(sample(1, "account", "42", "room", "a"), sample(2, "account", "42", "room", "b"),
            sample(3, "account", "42", "room", "b", "zone", "z"));
        assertEquals(Set.of("{room=\"a\"}", "{room=\"b\"}", "{room=\"b\", zone=\"z\"}"), shown(value, true).series().keySet());
        assertEquals(Set.of("__all__"), shown(vector(sample(1, "account", "42")), true).series().keySet());
    }

    @Test
    void showsTheFirst200Series() {
        Sample[] samples = IntStream.range(0, 201).mapToObj(i -> sample(i, "n", "%03d".formatted(200 - i))).toArray(Sample[]::new);
        WidgetResult result = shown(vector(samples), false);
        assertTrue(result.truncated());
        assertEquals(200, result.series().size());
        assertEquals(List.of(new TimePoint(T0, 200)), result.series().get("{n=\"000\"}"));
    }

    @Test
    void refusesWhatHasNoNumberPerSeries() {
        assertProblem("range vector", WidgetSeries.of(new QueryValue.Matrix(List.of()), true, false, UnaryOperator.identity()));
        assertProblem("the query returns a string", shown(new QueryValue.Text(0, "x"), false));
        FloatHistogram histogram = new FloatHistogram(ResetHint.UNKNOWN, 0, 0, 0, 0, 0, new Span[0], new double[0], new Span[0],
            new double[0], null);
        assertProblem("native histograms", shown(vector(new Sample(Labels.EMPTY, 0, 0, histogram, false)), false));
    }

    private static void assertProblem(String part, WidgetResult result) {
        assertEquals(422, result.status());
        assertTrue(result.problem().contains(part), result.problem());
        assertTrue(result.failed());
    }
}
