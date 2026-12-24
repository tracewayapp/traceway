package com.tracewayapp.traceway.queries.tracequery;

import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.array;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.attribute;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.decimal;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.memoryTrace;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.number;
import static com.tracewayapp.traceway.queries.tracequery.TraceFixture.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.tracequery.TraceFixture.TestSpan;
import io.opentelemetry.proto.common.v1.AnyValue;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/** The cases of Go's eval_test.go on whole traces. */
class SelectorTest {
    private static String names(Trace trace, String query) {
        List<SelectedSpan> spans = trace.spans().stream().map(SelectedSpan::of).toList();
        return new Selector(Interruption.after(Duration.ofMinutes(1))).select(TraceQuery.parse(query).pipeline(), spans).stream()
            .map(set -> set.stream().map(span -> span.span().otlp().getName()).collect(Collectors.joining(",")))
            .collect(Collectors.joining(" | "));
    }

    static Stream<Arguments> evaluated() {
        return Examples.pairs("evaluate.txt");
    }

    @ParameterizedTest
    @MethodSource("evaluated")
    void selects(String query, String expected) {
        assertEquals(expected, names(TraceFixture.requestTrace(), query));
    }

    static Stream<Arguments> bindings() {
        return Examples.pairs("bindings.txt");
    }

    @ParameterizedTest
    @MethodSource("bindings")
    void keepsTheEventAndLinkAFilterMatched(String query, String expected) {
        Trace trace = memoryTrace(
            new TestSpan("root", -1).event("a").event("b").link(text("id", "x")).link(text("id", "y")),
            new TestSpan("child", 0).event("b").link(text("id", "y")));
        assertEquals(expected, names(trace, query));
    }

    @Test
    void relatesTheSpansOfADeepTrace() {
        int depth = 20_000;
        List<TestSpan> spans = new ArrayList<>();
        for (int i = 0; i < depth; i++) {
            String name = i == 0 ? "root" : i == depth - 1 ? "leaf" : i == depth - 2 ? "near" : "n";
            spans.add(new TestSpan(name, i - 1).service("s").at(i, 1));
        }
        Trace trace = memoryTrace(1, spans);
        assertEquals("near,leaf", names(trace, "{} &<< { name = \"near\" }"));
        assertEquals("leaf", names(trace, "{ name = \"root\" } >> { name = \"leaf\" }"));
        assertEquals("root", names(trace, "{ name = \"leaf\" } << { name = \"root\" }"));
        assertEquals("leaf", names(trace, "{ } >> { name = \"leaf\" }"));
    }

    @Test
    void cutsACycleOfParents() {
        Trace trace = memoryTrace(new TestSpan("a", 1), new TestSpan("b", 0));
        assertTrue(Set.of("a", "b").contains(names(trace, "{ } >> { }")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '\'', value = {
        "{ .123code = -9223372036854775808 }; a", "{} | count() + 2 * 3 = 8; a,b", "{} | (count() + 2) * 3 = 12; a,b",
        "{} | count() + 2 * 3 = 12; ''"})
    void readsTheEdgesOfTheGrammar(String query, String expected) {
        Trace trace = memoryTrace(new TestSpan("a", -1).with(number("123code", Long.MIN_VALUE)), new TestSpan("b", 0).at(1, 0));
        assertEquals(expected, names(trace, query));
    }

    @Test
    void tagsMatchOnlyUnambiguousStrings() {
        var bytes = attribute("tenant", AnyValue.newBuilder().setBytesValue(ByteString.copyFromUtf8("abc")));
        Trace trace = memoryTrace(
            new TestSpan("bytes", -1).service("api").with(bytes),
            new TestSpan("conflict", -1).service("api").resource(text("service.name", "worker")),
            new TestSpan("valid", -1).service("api").with(text("tenant", "YWJj")));
        for (TraceSpan span : trace.spans()) {
            String name = span.otlp().getName();
            assertEquals(name.equals("valid"), span.hasTags(Map.of("tenant", "YWJj", "server_name", "api")), name);
            assertEquals(!name.equals("conflict"), span.hasTags(Map.of("server_name", "api")), name);
        }
    }

    @Test
    void takesTheServiceNameThatIngestStored() {
        Trace trace = memoryTrace(new TestSpan("root", -1).service("api").resource(text("service.name", "worker")));
        assertEquals("root", names(trace, "{resource.service.name=\"api\" && rootServiceName=\"api\"}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '\'', value = {
        "{ name = \"a\" || span.b = 1 && span.c = 1 }; ''", "{ name = \"a\" || (span.b = 1 && span.c = 1) }; a",
        "{ name = \"a\" } || { span.b = 1 } && { span.c = 1 }; ''", "{ name = \"a\" } || ({ span.b = 1 } && { span.c = 1 }); a"})
    void givesAndAndOrTheSamePrecedence(String query, String expected) {
        assertEquals(expected, names(memoryTrace(new TestSpan("a", -1)), query));
    }

    @ParameterizedTest
    @CsvSource({"{ span.tags != \"a\" }", "{ span.tags !~ \"a\" }"})
    void anEmptyArrayHoldsNothing(String query) {
        assertEquals("empty", names(memoryTrace(new TestSpan("empty", -1).with(array("tags")), new TestSpan("missing", 0)), query));
    }

    @Test
    void averagesWithoutOverflow() {
        Trace trace = memoryTrace(new TestSpan("a", -1).with(decimal("v", 1e308)), new TestSpan("b", 0).with(decimal("v", 1e308)));
        assertEquals("a,b", names(trace, "{} | avg(span.v) = 1e308"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '\'', value = {
        "{} | sum(span.offset) = 9007199254740993; a,b", "{} | sum(span.offset) = 9007199254740992; ''", "{} | sum(span.over) != 0; ''",
        "{} | sum(span.mixed) = 1.5; a,b", "{} | avg(span.n) = 1.5; a,b"})
    void sumsIntegersExactly(String query, String expected) {
        Trace trace = memoryTrace(
            new TestSpan("a", -1).with(number("offset", 9007199254740993L), number("over", Long.MAX_VALUE), number("mixed", 1), number("n", 1)),
            new TestSpan("b", 0).with(number("over", 1), decimal("mixed", 0.5), number("n", 2)));
        assertEquals(expected, names(trace, query));
    }
}
