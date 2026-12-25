package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.models.projects.Project;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** The tables of Go's trace_converter_test.go. */
class TraceConverterTest {
    private static final long START = 1_700_000_000_000_000_000L;
    private static final ByteString TRACE = ByteString.copyFrom("0123456789abcdef".getBytes());
    private static final ByteString OUTER = ByteString.copyFrom("outer---".getBytes());
    private static final ByteString MIDDLE = ByteString.copyFrom("middle--".getBytes());
    private static final ByteString INNER = ByteString.copyFrom("inner---".getBytes());
    private static final ByteString NONE = ByteString.EMPTY;
    private static final int HAS_IS_REMOTE = 0x100;
    private static final int IS_REMOTE = 0x200;

    private static ConvertedTraces convert(String framework, List<Span> spans) {
        Project project = new Project(UUID.randomUUID(), "Shop", "token", framework, 1, Instant.EPOCH, null, false,
                List.of(), List.of(), List.of(), List.of("en"));
        return TraceConverter.convert(null, project, ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(ResourceSpans.newBuilder().addScopeSpans(ScopeSpans.newBuilder().addAllSpans(spans)))
                .build());
    }

    private static Span.Builder span(ByteString id, ByteString parent, String name, Span.SpanKind kind) {
        return Span.newBuilder().setTraceId(TRACE).setSpanId(id).setParentSpanId(parent).setName(name).setKind(kind)
                .setStartTimeUnixNano(START).setEndTimeUnixNano(START + 1_000_000);
    }

    private static KeyValue text(String key, String value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
    }

    private static KeyValue number(String key, long value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setIntValue(value)).build();
    }

    private static Span server(ByteString id, ByteString parent, int flags) {
        return span(id, parent, "GET /users", Span.SpanKind.SPAN_KIND_SERVER).setFlags(flags)
                .addAttributes(text("http.request.method", "GET")).addAttributes(text("http.route", "/users")).build();
    }

    private static Span wrapper(ByteString id, ByteString parent) {
        return span(id, parent, "handle", Span.SpanKind.SPAN_KIND_INTERNAL).build();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "http.request.method, GET, http.route, /users/:id, 200, GET /users/:id",
        "http.request.method, GET, http.route, /users/:id, 404, GET /users/:id",
        "http.request.method, GET, http.route, /api/*, 404, GET /api/*",
        "http.request.method, GET, url.path, /wp-admin.php, 404, UNMATCHED",
        "http.request.method, GET, http.route, no-slash, 404, UNMATCHED",
        "http.request.method, GET, http.route, /, 404, UNMATCHED",
        "http.request.method, GET, http.route, /*, 404, UNMATCHED",
        "http.request.method, GET, http.route, /**, 404, UNMATCHED",
        "http.method, POST, url.path, /submit, 200, POST /submit",
        "http.request.method, GET, http.route, no-slash, 200, GET fallback"})
    void namesEndpoints(String methodKey, String method, String pathKey, String path, long status, String name) {
        Span span = span(OUTER, NONE, "fallback", Span.SpanKind.SPAN_KIND_SERVER)
                .addAttributes(text(methodKey, method)).addAttributes(text(pathKey, path))
                .addAttributes(number("http.response.status_code", status)).build();
        ConvertedTraces converted = convert("opentelemetry", List.of(span));
        assertEquals(name, converted.endpoints().getFirst().endpoint());
    }

    static Stream<Arguments> nestedServerSpans() {
        Span client = span(OUTER, NONE, "GET", Span.SpanKind.SPAN_KIND_CLIENT).build();
        return Stream.of(
                arguments("local parent by flags", List.of(server(OUTER, NONE, 0), server(INNER, OUTER, HAS_IS_REMOTE)), 1),
                arguments("local parent, other batch", List.of(server(INNER, OUTER, HAS_IS_REMOTE)), 1),
                arguments("remote parent", List.of(server(OUTER, NONE, 0), server(INNER, OUTER, HAS_IS_REMOTE | IS_REMOTE)), 2),
                arguments("no flags, same batch", List.of(server(OUTER, NONE, 0), server(INNER, OUTER, 0)), 1),
                arguments("no flags, other batch", List.of(server(INNER, OUTER, 0)), 1),
                arguments("no flags, calling client", List.of(client, server(INNER, OUTER, 0)), 1),
                arguments("no flags, wrapper above", List.of(wrapper(OUTER, NONE), server(INNER, OUTER, 0)), 1),
                arguments("local, wrapper above", List.of(wrapper(OUTER, NONE), server(INNER, OUTER, HAS_IS_REMOTE)), 1),
                arguments("nested through a wrapper", List.of(server(OUTER, NONE, 0), wrapper(MIDDLE, OUTER), server(INNER, MIDDLE, HAS_IS_REMOTE)), 1),
                arguments("parent cycle", List.of(wrapper(OUTER, MIDDLE), wrapper(MIDDLE, OUTER), server(INNER, MIDDLE, 0)), 1));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nestedServerSpans")
    void aNestedServerSpanIsOneRequest(String name, List<Span> spans, int endpoints) {
        ConvertedTraces converted = convert("opentelemetry", spans);
        assertEquals(endpoints, converted.endpoints().size());
        assertEquals(spans.size(), converted.spans().size());
    }

    @Test
    void browserProjectsStoreSpansOnly() {
        ConvertedTraces converted = convert("react", List.of(server(OUTER, NONE, 0)));
        assertEquals(0, converted.endpoints().size());
        assertEquals(1, converted.spans().size());
    }

    @Test
    void countsSpansWithoutValidIds() {
        ConvertedTraces converted = convert("opentelemetry",
                List.of(wrapper(ByteString.copyFrom(new byte[8]), NONE), wrapper(OUTER, NONE), wrapper(INNER, ByteString.copyFrom(new byte[3]))));
        assertEquals(2, converted.invalidSpans());
        assertEquals(1, converted.spans().size());
    }

    static Stream<Arguments> stackTraces() {
        String go = "goroutine 1 [running]:\nmain.foo()\n\t/app/main.go:10";
        String java = "org.example.EmptyResult: expected 1, actual 0\n\tat com.example.UserService.getUser(UserService.java:38)";
        String bare = "java.lang.NullPointerException\n\tat com.example.Service.run(Service.java:10)";
        return Stream.of(
                arguments("RuntimeError", "something failed", "", "RuntimeError: something failed"),
                arguments("RuntimeError", "something failed", go, "RuntimeError: something failed\n" + go),
                arguments("org.example.EmptyResult", "expected 1, actual 0", java, java),
                arguments("java.lang.NullPointerException", "", bare, bare),
                arguments("", "", "", "unknown exception"));
    }

    @ParameterizedTest
    @MethodSource("stackTraces")
    void headsAStackTraceOnce(String type, String message, String trace, String formatted) {
        assertEquals(formatted, StackTraces.format(type, message, trace));
    }
}
