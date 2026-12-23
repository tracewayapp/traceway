package com.tracewayapp.traceway.queries.tracequery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Decimal;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Elapsed;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Flag;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Int;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Many;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Text;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The cases of Go's eval_test.go on single values. */
class ValueMathTest {
    private static final Many NUMBERS = new Many(List.of(new Int(1), new Int(5)));

    private static boolean matches(TraceValue left, String operator, TraceValue right) {
        return ValueMath.matches(operator, left, right, null);
    }

    @Test
    void comparesArraysByTheirElements() {
        assertTrue(matches(NUMBERS, "=", new Int(5)));
        assertFalse(matches(NUMBERS, "!=", new Int(5)));
        assertTrue(matches(NUMBERS, ">", new Int(4)));
        assertFalse(matches(NUMBERS, "<", new Int(1)));
        assertFalse(matches(new Many(List.of(new Int(1))), "!=", TraceValue.MISSING));
    }

    @Test
    void comparesOnlyRelatedTypes() {
        assertTrue(matches(new Int(3), "=", new Decimal(3)));
        assertFalse(matches(new Text("3"), "=", new Int(3)));
        assertFalse(matches(new Text("3"), "!=", new Int(3)));
        assertTrue(matches(new Flag(true), "=", new Flag(true)));
        assertFalse(matches(new Flag(false), "<", new Flag(true)));
        assertTrue(matches(new Elapsed(1_000_000_000), "=", new Int(1_000_000_000)));
        assertFalse(matches(TraceValue.MISSING, "=", TraceValue.MISSING));
    }

    @Test
    void comparesIntegersWithDecimalsExactly() {
        record Pair(TraceValue greater, TraceValue less) {}
        for (Pair pair : List.of(new Pair(new Int(9007199254740993L), new Decimal(9007199254740992.0)),
            new Pair(new Decimal(0x1p63), new Int(Long.MAX_VALUE)), new Pair(new Int(-3), new Decimal(-3.5)))) {
            assertFalse(matches(pair.greater, "=", pair.less));
            assertTrue(matches(pair.greater, ">", pair.less));
            assertTrue(matches(pair.less, "<", pair.greater));
        }
    }

    @Test
    void keysTellValuesOfDifferentTypesApart() {
        List<Many> arrays = Stream.of(new Decimal(Double.NaN), new Decimal(Double.POSITIVE_INFINITY), new Int(1), new Text("NaN"), new Decimal(1))
            .map(value -> new Many(List.of(value))).toList();
        assertEquals(arrays.size(), arrays.stream().map(TraceValue::key).distinct().count());
        assertNotEquals(key("a", "u,\"span.b\"=bv"), key("a,\"span.b\"=bu", "v"));
    }

    private static String key(String a, String b) {
        return SpanLabel.key(List.of(new SpanLabel("span.a", new Text(a)), new SpanLabel("span.b", new Text(b))));
    }

    @Test
    void labelsTellValuesOfDifferentTypesApart() {
        Set<Labels> labels = Stream.of(new Int(1), new Decimal(1), new Text("1"), new Text("#int:1"), TraceValue.MISSING, new Text(""))
            .map(value -> SpanLabel.plain(List.of(new SpanLabel("span.a", value)))).collect(Collectors.toSet());
        assertEquals(6, labels.size());
    }

    @Test
    void writesNestedArraysAsJson() {
        TraceValue inner = new Many(List.of(new Text("a"), TraceValue.MISSING, new Decimal(Double.POSITIVE_INFINITY)));
        assertEquals("[[\"a\",null,\"+Inf\"],2]", new Many(List.of(inner, new Int(2))).text());
    }
}
