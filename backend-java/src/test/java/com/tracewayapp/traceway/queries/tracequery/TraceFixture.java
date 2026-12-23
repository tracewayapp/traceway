package com.tracewayapp.traceway.queries.tracequery;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.db.TelemetryFixture;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.telemetry.store.SpanContext;
import com.tracewayapp.traceway.telemetry.store.SpanRow;
import com.tracewayapp.traceway.telemetry.store.SpanTimes;
import com.tracewayapp.traceway.telemetry.store.SpanWrite;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.ArrayValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Test traces, in memory and in a SQLite database. */
final class TraceFixture {
    static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");
    static final int TRACES = 40;
    private static final Instant MEMORY_START = Instant.ofEpochSecond(1_700_000_000);

    final UUID project = UUID.randomUUID();
    final SpanStore store;
    private final Database database;

    TraceFixture(Path directory) {
        database = TelemetryFixture.create(directory);
        store = new SqliteSpanStore(database);
    }

    /** A span of a test trace: the span itself without ids and times, and the rest of what it needs. */
    static final class TestSpan {
        final Span.Builder span = Span.newBuilder();
        private final List<KeyValue> resource = new ArrayList<>();
        private final int parent;
        private String service = "";
        private long start;
        private long duration;

        /** @param parent the index of the parent in the trace, -1 for a root */
        TestSpan(String name, int parent) {
            span.setName(name);
            this.parent = parent;
        }

        TestSpan service(String name) {
            service = name;
            return this;
        }

        TestSpan at(long startMillis, long durationMillis) {
            start = startMillis;
            duration = durationMillis;
            return this;
        }

        TestSpan kind(Span.SpanKind kind) {
            span.setKind(kind);
            return this;
        }

        TestSpan failed() {
            span.setStatus(Status.newBuilder().setCode(Status.StatusCode.STATUS_CODE_ERROR));
            return this;
        }

        TestSpan with(KeyValue... attributes) {
            span.addAllAttributes(List.of(attributes));
            return this;
        }

        TestSpan resource(KeyValue... attributes) {
            resource.addAll(List.of(attributes));
            return this;
        }

        TestSpan event(String name, KeyValue... attributes) {
            span.addEvents(Span.Event.newBuilder().setName(name).addAllAttributes(List.of(attributes)));
            return this;
        }

        TestSpan link(KeyValue... attributes) {
            span.addLinks(Span.Link.newBuilder().addAllAttributes(List.of(attributes)));
            return this;
        }
    }

    static KeyValue attribute(String key, AnyValue.Builder value) {
        return KeyValue.newBuilder().setKey(key).setValue(value).build();
    }

    static KeyValue text(String key, String value) {
        return attribute(key, AnyValue.newBuilder().setStringValue(value));
    }

    static KeyValue number(String key, long value) {
        return attribute(key, AnyValue.newBuilder().setIntValue(value));
    }

    static KeyValue decimal(String key, double value) {
        return attribute(key, AnyValue.newBuilder().setDoubleValue(value));
    }

    static KeyValue array(String key, String... values) {
        ArrayValue.Builder array = ArrayValue.newBuilder();
        List.of(values).forEach(value -> array.addValues(AnyValue.newBuilder().setStringValue(value)));
        return attribute(key, AnyValue.newBuilder().setArrayValue(array));
    }

    private static ByteString spanId(int trace, int index) {
        return ByteString.fromHex("%08x%08x".formatted(trace + 1, index + 1));
    }

    private static String hex(ByteString id) {
        return HexFormat.of().formatHex(id.toByteArray());
    }

    private static List<SpanWrite> writes(UUID project, int trace, Instant start, List<TestSpan> spans) {
        List<SpanWrite> writes = new ArrayList<>();
        for (int i = 0; i < spans.size(); i++) {
            TestSpan test = spans.get(i);
            Instant begin = start.plusMillis(test.start);
            Span.Builder builder = test.span.clone().setTraceId(ByteString.fromHex("%032x".formatted(trace + 1))).setSpanId(spanId(trace, i))
                .setStartTimeUnixNano(SpanTimes.toNanos(begin)).setEndTimeUnixNano(SpanTimes.toNanos(begin.plusMillis(test.duration)));
            if (test.parent >= 0) {
                builder.setParentSpanId(spanId(trace, test.parent));
            }
            Span span = builder.build();
            SpanContext context = SpanContext.ofNative(
                Resource.newBuilder().addAttributes(text("service.name", test.service)).addAllAttributes(test.resource).build(),
                InstrumentationScope.newBuilder().setName("test").build());
            writes.add(new SpanWrite(project, hex(span.getTraceId()), hex(span.getSpanId()), hex(span.getParentSpanId()), span.getName(), begin,
                Duration.ofMillis(test.duration).toNanos(), span.getKindValue(), span.getStatus().getCodeValue(), test.service, "test", null,
                span, context));
        }
        return writes;
    }

    private static SpanRow row(SpanWrite write) {
        try {
            return SpanRow.of(write);
        } catch (SpanRow.InvalidSpanException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static Trace memoryTrace(int trace, List<TestSpan> spans) {
        List<StoredSpan> stored = writes(UUID.randomUUID(), trace, MEMORY_START, spans).stream().map(write -> {
            byte[] payload = row(write).payload();
            return new StoredSpan(write.traceId(), write.spanId(), write.parentSpanId(), write.duration(), payload, payload);
        }).toList();
        return Trace.of(stored, Map.of(), Interruption.after(Duration.ofMinutes(1)));
    }

    static Trace memoryTrace(TestSpan... spans) {
        return memoryTrace(0, List.of(spans));
    }

    /** The span with another payload, in a trace of its own. */
    static TraceSpan alone(Span.Builder span) {
        ResourceSpans resource = ResourceSpans.newBuilder().setResource(Resource.newBuilder().addAttributes(text("service.name", "api"))).build();
        TraceSpan alone = new TraceSpan(resource.getResource(), InstrumentationScope.getDefaultInstance(), span.build(), "1", "");
        Trace.of(List.of(alone));
        return alone;
    }

    /**
     * A request: the api calls the database twice and a cache once; the second query fails, and the worker picks up a job that
     * the request queued.
     */
    static Trace requestTrace() {
        TestSpan failed = new TestSpan("SELECT", 0).service("api").at(50, 120).kind(Span.SpanKind.SPAN_KIND_CLIENT).failed()
            .with(text("db.system", "postgresql")).event("exception", text("exception.message", "deadlock detected"));
        failed.span.getEventsBuilder(0).setTimeUnixNano(SpanTimes.toNanos(MEMORY_START.plusMillis(100)));
        return memoryTrace(
            new TestSpan("GET /orders", -1).service("api").at(0, 300).kind(Span.SpanKind.SPAN_KIND_SERVER)
                .with(text("http.route", "/orders")).resource(text("env", "prod")),
            new TestSpan("SELECT", 0).service("api").at(10, 30).kind(Span.SpanKind.SPAN_KIND_CLIENT).with(text("db.system", "postgresql")),
            failed,
            new TestSpan("pool.acquire", 2).service("api").at(51, 5).kind(Span.SpanKind.SPAN_KIND_INTERNAL),
            new TestSpan("cache.get", 0).service("api").at(200, 2).kind(Span.SpanKind.SPAN_KIND_CLIENT).with(number("http.status_code", 200)),
            new TestSpan("process", 0).service("worker").at(250, 40).kind(Span.SpanKind.SPAN_KIND_CONSUMER)
                .with(number("http.status_code", 500), array("tags", "a", "b")));
    }

    void insert(int trace, Instant start, TestSpan... spans) {
        insert(writes(project, trace, start, List.of(spans)));
    }

    void insert(List<SpanWrite> writes) {
        database.inTransaction(handle -> {
            var batch = handle.prepareBatch("INSERT INTO spans_v2 (project_id, trace_id, span_id, parent_span_id, name, span_kind, status_code,"
                + " service_name, start_time_unix_nano, end_time_unix_nano, duration, recorded_at, span_attributes, otlp)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
            for (SpanWrite span : writes) {
                SpanRow row = row(span);
                Object[] values = {span.projectId().toString(), span.traceId(), span.spanId(), span.parentSpanId(), span.name(), span.spanKind(),
                    span.statusCode(), span.serviceName(), Long.toUnsignedString(row.source().getStartTimeUnixNano()),
                    Long.toUnsignedString(row.source().getEndTimeUnixNano()), span.duration(), SqlTimes.fixedNano(row.recordedAt()),
                    GoJson.encodeString(row.attributes()), row.payload()};
                for (int i = 0; i < values.length; i++) {
                    batch.bind(i, values[i]);
                }
                batch.add();
            }
            return batch.execute();
        });
    }

    /** A request to the api every 30 seconds, every fifth with a failed query, and a job of the worker with every fourth. */
    void insertTestTraces() {
        for (int i = 0; i < TRACES; i++) {
            String route = i % 2 == 1 ? "/users" : "/orders";
            Instant start = T0.plusSeconds(30L * i);
            TestSpan query = new TestSpan("SELECT", 0).service("api").at(10, 10L * (i % 10 + 1)).kind(Span.SpanKind.SPAN_KIND_CLIENT)
                .with(text("db.system", "postgresql"));
            if (i % 5 == 0) {
                query.failed().event("exception", text("exception.message", "deadlock"));
            }
            insert(i, start, new TestSpan("GET " + route, -1).service("api").at(0, 100 + i).kind(Span.SpanKind.SPAN_KIND_SERVER)
                .with(text("http.route", route), number("http.status_code", 200 + i % 5 / 4 * 300)), query);
            if (i % 4 == 0) {
                insert(1000 + i, start.plusSeconds(1), new TestSpan("sync", -1).service("worker").at(0, 50)
                    .kind(Span.SpanKind.SPAN_KIND_CONSUMER));
            }
        }
        // A span stored twice, as a retried export leaves it: the longer one wins.
        insert(0, T0, new TestSpan("GET /orders", -1).service("api").at(0, 1).kind(Span.SpanKind.SPAN_KIND_SERVER));
        // The spans of other projects are never read.
        insert(writes(UUID.randomUUID(), 5000, T0, List.of(new TestSpan("GET /orders", -1).service("api").at(0, 1))));
    }
}
