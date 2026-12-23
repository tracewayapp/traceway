package com.tracewayapp.traceway.queries.tracequery;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.queries.QueryError;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of Go's syntax_test.go. */
class TraceqlParserTest {
    static List<String> accepted() {
        return Examples.lines("accepted.txt");
    }

    @ParameterizedTest
    @MethodSource("accepted")
    void accepts(String query) {
        assertDoesNotThrow(() -> TraceQuery.parse(query));
    }

    static Stream<Arguments> rejected() {
        return Examples.pairs("rejected.txt");
    }

    @ParameterizedTest
    @MethodSource("rejected")
    void rejects(String query, String reason) {
        String message = assertThrows(QueryError.class, () -> TraceQuery.parse(query)).getMessage();
        assertTrue(message.contains(reason), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{ .v = 9223372036854775808 }", "{ .v = -9223372036854775809 }", "{} | compare({},2,0)", "{} | compare({},2,8,7)",
        "{} | rate() by (link:spanID)", "{} | rate() by (event:name)", "{} | max_over_time(event.n)", "by(name) | rate()",
        "{name = \"v\" \"100%s\"}"})
    void rejectsAtTheEdges(String query) {
        assertThrows(QueryError.class, () -> TraceQuery.parse(query));
    }

    @Test
    void acceptsAWindowFromTheEpoch() {
        SpanMetric metric = TraceQuery.parse("{} | compare({},2,0,9)").metric();
        assertEquals(new SpanMetric.Window(0, 9), metric.comparison().window());
    }

    @Test
    void limitsTheLength() {
        assertThrows(QueryError.class, () -> TraceQuery.parse("{ .a = \"" + "x".repeat(TraceQuery.MAX_QUERY_LENGTH) + "\" }"));
    }

    @Test
    void parsesDeepNesting() {
        assertDoesNotThrow(() -> TraceQuery.parse("{ " + "(".repeat(8000) + ".a = 1" + ")".repeat(8000) + " }"));
    }

    @Test
    void countsPositionsInBytes() {
        String message = assertThrows(QueryError.class, () -> TraceQuery.parse("{ .a = \"\u00e9\" $ }")).getMessage();
        assertEquals("at position 12: unexpected character '$'", message);
    }

    @Test
    void readsLeftToRightExceptForStructuralOperators() {
        var filter = (SpansetExpr.Filter) selection("{ .a = 1 || .b = 2 && .c = 3 }");
        var condition = (FieldExpr.Binary) filter.condition();
        assertEquals("&&", condition.operator());
        assertEquals("||", assertInstanceOf(FieldExpr.Binary.class, condition.left()).operator());
        var spansets = (SpansetExpr.Combined) selection("{ name = \"a\" } || { name = \"b\" } > { name = \"c\" }");
        assertEquals("||", spansets.operator());
        assertEquals(">", assertInstanceOf(SpansetExpr.Combined.class, spansets.right()).operator());
    }

    private static SpansetExpr selection(String query) {
        return ((Pipeline.Selection) TraceQuery.parse(query).pipeline().stages().getFirst()).expr();
    }

    static Stream<Arguments> predicates() {
        return Examples.pairs("predicates.txt");
    }

    @ParameterizedTest
    @MethodSource("predicates")
    void pushesConditionsDown(String query, String predicate) {
        assertEquals(predicate, describe(SpanCondition.of(TraceQuery.parse(query))));
    }

    private static String describe(SpanCondition condition) {
        return switch (condition) {
            case SpanCondition.Any _ -> "true";
            case SpanCondition.Compare(var field, var operator, var value) -> field.name().toLowerCase() + operator + value;
            case SpanCondition.Holds(_, var value) -> "attribute=" + value;
            case SpanCondition.AllOf(var parts) -> parts.stream().map(TraceqlParserTest::describe).collect(Collectors.joining(",", "and(", ")"));
            case SpanCondition.AnyOf(var parts) -> parts.stream().map(TraceqlParserTest::describe).collect(Collectors.joining(",", "or(", ")"));
        };
    }

    @ParameterizedTest
    @CsvSource({"1d, PT24H", "1w, PT168H", "1y, PT8760H", "1w1d1h30m, PT193H30M", "1h30m, PT1H30M", "1.5s, PT1.5S"})
    void readsDurations(String literal, Duration expected) {
        TraceqlToken token = TraceqlLexer.lex(literal).getFirst();
        assertEquals(new TraceValue.Elapsed(expected.toNanos()), token.literal());
    }
}
