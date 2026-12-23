package com.tracewayapp.traceway.queries.tracequery;

import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.array;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.QueryException;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Text;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.Span;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The cases of Go's compare_test.go. */
class SpanComparisonTest {
    private final Interruption interruption = Interruption.after(Duration.ofMinutes(1));
    private final MetricGrid grid = new MetricGrid(TraceLimits.DEFAULT, 1, 1);

    private SpanComparison comparison(String query) {
        return new SpanComparison(TraceQuery.parse(query).metric().comparison(), grid, interruption);
    }

    private static TraceSpan span(String name, KeyValue... attributes) {
        return TraceFixture.alone(Span.newBuilder().setName(name).addAllAttributes(List.of(attributes)));
    }

    private static Map<String, Long> counts(SpanComparison comparison) {
        return comparison.rows().stream().collect(Collectors.toMap(row -> SpanLabel.key(row.labels()), row -> row.cells().get(0).spans()));
    }

    private static String key(String type, String attribute, TraceValue value) {
        return SpanLabel.key(SpanComparison.labels(type, attribute, value));
    }

    @Test
    void countsAnAttributeOncePerSpan() {
        SpanComparison comparison = comparison("{} | compare({})");
        comparison.observe(span("a", text("key", "obsolete"), text("key", "one")), 0);
        assertEquals(1, counts(comparison).get(key("selection", "span.key", new Text("one"))));
        assertEquals(1, counts(comparison).get(key("selection_total", "span.key", TraceValue.MISSING)));
    }

    @Test
    void stopsWhenCanceled() {
        SpanComparison comparison = comparison("{} | compare({})");
        interruption.cancel();
        assertThrows(QueryException.class, () -> comparison.observe(span("a"), 0));
        assertTrue(grid.rows().isEmpty());
    }

    @Test
    void countsArraysInTotalsOnly() {
        SpanComparison comparison = comparison("{} | compare({})");
        comparison.observe(span("a", array("tags"), array("tags"), KeyValue.newBuilder().setKey("missing").build()), 0);
        String total = key("selection_total", "span.tags", TraceValue.MISSING);
        assertEquals(1, counts(comparison).get(total));
        for (String key : counts(comparison).keySet()) {
            assertFalse(key.contains("span.missing") || key.contains("span.tags") && !key.equals(total), key);
        }
    }

    @Test
    void totalsCountValuesThatAreNotTracked() {
        SpanComparison comparison = comparison("{} | compare({}, 1)");
        for (int i = 0; i <= SpanComparison.MAX_VALUES; i++) {
            comparison.observe(span(Integer.toString(i)), 0);
        }
        assertEquals(SpanComparison.MAX_VALUES + 1, counts(comparison).get(key("selection_total", "span:name", TraceValue.MISSING)));
    }

    @Test
    void ranksTheValuesOfEachAttributeOnTheirOwn() {
        SpanComparison comparison = comparison("{} | compare({}, 1)");
        String other = "a\0" + new Text("x").key();
        for (String value : List.of("rare", "common", "common")) {
            comparison.observe(span("s", text("a", "x\0" + new Text("rare").key()), text(other, value)), 0);
        }
        assertFalse(counts(comparison).containsKey(key("selection", "span." + other, new Text("rare"))));
        assertTrue(counts(comparison).containsKey(key("selection", "span." + other, new Text("common"))));
    }
}
