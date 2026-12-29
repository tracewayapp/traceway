package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import com.tracewayapp.traceway.repositories.telemetry.SpanRow;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.services.ingest.Healthchecks;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.TEXTS;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.attribute;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.attributes;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.hex;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.integer;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.list;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.map;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.pick;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.scalar;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Whatever is read in place becomes the same rows as through {@link TraceConverter}. */
class PlainSpansTest {
    private static final Project PROJECT = new Project(UUID.randomUUID(), "Shop", "token", "opentelemetry", 1, Instant.EPOCH,
            null, true, List.of("/warm*"), List.of(), List.of(), List.of("en"));
    private static final long NOW = 1_790_000_000_000_000_000L;

    /** Keeps the rows as lists of their values. */
    private static final class Spans implements SpanRows {
        private final List<List<Object>> rows = new ArrayList<>();
        private SpanContext context;
        private String serviceName;

        @Override
        public void in(SpanContext nextContext, String nextServiceName) {
            context = nextContext;
            serviceName = nextServiceName;
        }

        @Override
        public void add(Row row) {
            rows.add(Arrays.asList(hex(row.traceId), hex(row.spanId), hex(row.parentSpanId), row.name.toString(), row.kind,
                    row.statusCode, row.statusMessage.toString(), row.start, row.end, row.duration(), row.traceState.toString(),
                    row.flags, row.droppedAttributes, row.droppedEvents, row.droppedLinks, map(row.attributes),
                    HexFormat.of().formatHex(row.payload.bytes(), row.payload.offset(), row.payload.offset()
                    + row.payload.length()),
                    serviceName, values(context)));
        }

        static List<Object> values(SpanContext context) {
            return List.of(context.scopeName(), context.scopeVersion(), context.resourceSchemaUrl(), context.scopeSchemaUrl(),
                    context.resourceJson(), context.scopeJson(), HexFormat.of().formatHex(context.resourceEnvelope()),
                    HexFormat.of().formatHex(context.scopeEnvelope()));
        }

        @Override
        public int count() {
            return rows.size();
        }

        @Override
        public boolean fits() {
            return true;
        }

        @Override
        public void insert() {}

        @Override
        public void close() {}
    }

    private static final class Endpoints implements EndpointRows {
        private final List<Endpoint> rows = new ArrayList<>();
        private String appVersion;
        private String serverName;

        @Override
        public void in(String nextAppVersion, String nextServerName) {
            appVersion = nextAppVersion;
            serverName = nextServerName;
        }

        @Override
        public void add(Row row, SpanRows.Row span) {
            rows.add(new Endpoint(row.id, PROJECT.id(), row.endpoint.toString(), span.duration(), SpanTimes.toInstant(span.start),
                    row.statusCode, row.bodySize, row.clientIp.toString(), map(span.attributes), appVersion, serverName,
                    hex(span.traceId), hex(span.spanId), hex(span.parentSpanId), row.isStream, span.parentSpanId.length() == 0));
        }

        @Override
        public int count() {
            return rows.size();
        }

        @Override
        public void insert() {}

        @Override
        public void close() {}
    }

    /** Null when the export is left to the converter. */
    private static List<Object> readInPlace(byte[] export) {
        Spans spans = new Spans();
        Endpoints endpoints = new Endpoints();
        PlainSpans.Result result = PlainSpans.read(PROJECT, export, spans, endpoints);
        return result == null ? null : List.of(spans.rows, endpoints.rows, result.tasks(), result.healthchecks());
    }

    private static List<Object> convert(byte[] export) throws Exception {
        ConvertedTraces converted = TraceConverter.convert(null, PROJECT, ExportTraceServiceRequest.parseFrom(export));
        Healthchecks.Filtered filtered = Healthchecks.filter(PROJECT, converted.endpoints(), converted.exceptions());
        Set<Healthchecks.SpanKey> retained = new HashSet<>();
        filtered.endpoints().forEach(row -> retained.add(new Healthchecks.SpanKey(row.traceId(), row.spanId())));
        converted.tasks().forEach(row -> retained.add(new Healthchecks.SpanKey(row.traceId(), row.spanId())));
        List<List<Object>> spans = new ArrayList<>();
        for (SpanWrite span : Healthchecks.dropSubtrees(converted.spans(), filtered.dropped(), retained)) {
            Span source = span.otlp();
            SpanRow row = SpanRow.of(span);
            assertEquals(List.of("[]", "[]"), List.of(row.eventsJson(), row.linksJson()));
            assertEquals(SpanTimes.toInstant(source.getStartTimeUnixNano()), row.recordedAt());
            assertEquals(span.scopeName(), row.context().scopeName());
            spans.add(Arrays.asList(span.traceId(), span.spanId(), span.parentSpanId(), span.name(), span.spanKind(),
                    span.statusCode(), source.getStatus().getMessage(), source.getStartTimeUnixNano(),
                    source.getEndTimeUnixNano(),
                    span.duration(), source.getTraceState(), source.getFlags(), source.getDroppedAttributesCount(),
                    source.getDroppedEventsCount(), source.getDroppedLinksCount(), row.attributes(),
                    HexFormat.of().formatHex(source.toByteArray()), span.serviceName(), Spans.values(row.context())));
        }
        assertEquals(List.of(), Stream.of(converted.exceptions(), converted.aiTraces()).flatMap(Collection::stream).toList());
        assertEquals(0, converted.invalidSpans());
        return List.of(spans, filtered.endpoints().stream().map(PlainSpansTest::withAttributes).toList(),
                converted.tasks().stream().map(PlainSpansTest::withAttributes).toList(), filtered.dropped().size());
    }

    /** None are stored as no attributes. */
    private static Endpoint withAttributes(Endpoint e) {
        return e.attributes() != null ? e : new Endpoint(e.id(), e.projectId(), e.endpoint(), e.duration(), e.recordedAt(),
                e.statusCode(), e.bodySize(), e.clientIP(), Map.of(), e.appVersion(), e.serverName(), e.traceId(), e.spanId(),
                e.parentSpanId(), e.isStream(), e.isRoot());
    }

    private static Task withAttributes(Task t) {
        return t.attributes() != null ? t : new Task(t.id(), t.projectId(), t.taskName(), t.duration(), t.recordedAt(),
                t.clientIP(), Map.of(), t.appVersion(), t.serverName(), t.traceId(), t.spanId(),
                t.parentSpanId(), t.isRoot());
    }

    private static ByteString id(Random random, int size, int different) {
        byte[] id = new byte[size];
        id[size - 1] = (byte) (1 + random.nextInt(different));
        return ByteString.copyFrom(id);
    }

    private static List<KeyValue> http(Random random) {
        List<KeyValue> attributes = new ArrayList<>();
        for (String key : List.of("http.route", "http.request.method", "http.method", "url.path", "client.address", "net.peer.ip",
                "console.command", "http.response.status_code", "http.status_code", "http.response.body.size",
                "http.response_content_length")) {
            for (int i = random.nextInt(4); i > 1; i--) {
                attributes.add(attribute(key, switch (random.nextInt(6)) {
                    case 0 -> scalar(random);
                    case 1, 2 -> integer(random.nextInt(5) == 0 ? random.nextLong() : pickStatus(random));
                    default -> text(pick(random, "GET", "HEAD", "POST", "/", "/*", "/api/users/{id}", "/health", "/warmup", "",
                            "x"));
                }));
            }
        }
        return attributes;
    }

    private static long pickStatus(Random random) {
        return new long[] {101, 200, 404, 500}[random.nextInt(4)];
    }

    private static Span span(Random random, int traces, int spans) {
        Span.Builder span = Span.newBuilder().setTraceId(id(random, 16, traces)).setSpanId(id(random, 8, spans))
                .setName(pick(random, TEXTS)).setKindValue(random.nextInt(6)).setStartTimeUnixNano(NOW + random.nextInt())
                .setFlags(random.nextInt(4) << 8);
        if (random.nextInt(8) > 0) {
            span.setEndTimeUnixNano(random.nextInt(50) == 0 ? random.nextLong() : span.getStartTimeUnixNano() + random.nextInt());
        }
        if (random.nextInt(2) == 0) {
            span.setParentSpanId(random.nextInt(10) == 0 ? ByteString.copyFrom(new byte[8]) : id(random, 8, spans));
        }
        if (random.nextInt(3) == 0) {
            span.setStatus(Status.newBuilder().setCodeValue(random.nextInt(3)).setMessage(pick(random, TEXTS)));
        }
        if (random.nextInt(5) == 0) {
            span.setTraceState(pick(random, TEXTS)).setDroppedAttributesCount(random.nextInt(3))
                    .setDroppedEventsCount(random.nextInt(300)).setDroppedLinksCount(random.nextInt(2));
        }
        return span.addAllAttributes(attributes(random)).addAllAttributes(http(random)).build();
    }

    private static ExportTraceServiceRequest export(Random random) {
        ExportTraceServiceRequest.Builder export = ExportTraceServiceRequest.newBuilder();
        int traces = 1 + random.nextInt(100);
        int spans = 1 + random.nextInt(100);
        for (int i = random.nextInt(3); i >= 0; i--) {
            ResourceSpans.Builder resource = ResourceSpans.newBuilder().setSchemaUrl(pick(random, TEXTS));
            if (random.nextInt(4) > 0) {
                resource.setResource(Resource.newBuilder().addAttributes(attribute("service.name", text(pick(random, TEXTS))))
                        .addAttributes(attribute(pick(random, "service.version", "cloudflare.script_version.id"), text("a-b")))
                        .addAllAttributes(attributes(random)));
            }
            for (int j = random.nextInt(3); j > 0; j--) {
                ScopeSpans.Builder scope = ScopeSpans.newBuilder().setSchemaUrl(pick(random, TEXTS));
                if (random.nextInt(4) > 0) {
                    scope.setScope(InstrumentationScope.newBuilder().setName(pick(random, TEXTS)).setVersion(pick(random, TEXTS))
                            .addAllAttributes(attributes(random)));
                }
                for (int k = random.nextInt(4); k > 0; k--) {
                    scope.addSpans(span(random, traces, spans));
                }
                resource.addScopeSpans(scope);
            }
            export.addResourceSpans(resource);
        }
        return export.build();
    }

    @Test
    void readsTheSameRows() throws Exception {
        Random random = new Random(1);
        int read = 0;
        for (int i = 0; i < 30_000; i++) {
            byte[] export = export(random).toByteArray();
            List<Object> inPlace = readInPlace(export);
            if (inPlace != null) {
                assertEquals(convert(export), inPlace, "export " + i);
                read++;
            }
        }
        assertTrue(read > 10_000, read + " were read in place");
    }

    /** The converter refuses the ones that are broken, and reads the rest as the protobuf library does. */
    @Test
    void readsNothingElseFromBrokenOrStrangeExports() throws Exception {
        Random random = new Random(2);
        int read = 0;
        for (int i = 0; i < 100_000; i++) {
            byte[] export = export(random).toByteArray();
            for (int changes = 1 + random.nextInt(3); changes > 0; changes--) {
                export[random.nextInt(export.length)] = (byte) random.nextInt(256);
            }
            List<Object> inPlace = readInPlace(export);
            if (inPlace != null) {
                assertEquals(convert(export), inPlace, "export " + i);
                read++;
            }
        }
        assertTrue(read > 1000, read + " were read in place");
    }

    private static Span.Builder request(int id) {
        return Span.newBuilder().setTraceId(ByteString.copyFrom(new byte[16]).substring(1)
                .concat(ByteString.copyFrom(new byte[] {1})))
                .setSpanId(ByteString.copyFrom(new byte[] {0, 0, 0, 0, 0, 0, 0, (byte) id})).setName("request")
                .setKind(Span.SpanKind.SPAN_KIND_SERVER).setStartTimeUnixNano(NOW).setEndTimeUnixNano(NOW + 5)
                .addAttributes(attribute("http.route", text("/orders"))).addAttributes(attribute("http.method", text("GET")));
    }

    private static byte[] export(Span.Builder... spans) {
        ScopeSpans.Builder scope = ScopeSpans.newBuilder();
        for (Span.Builder span : spans) {
            scope.addSpans(span);
        }
        return ExportTraceServiceRequest.newBuilder().addResourceSpans(ResourceSpans.newBuilder().addScopeSpans(scope))
                .build().toByteArray();
    }

    private static byte[] changed(Consumer<Span.Builder> change) {
        Span.Builder span = request(1);
        change.accept(span);
        return export(span);
    }

    @Test
    void leavesWhatIsMoreThanARow() {
        assertNotNull(readInPlace(changed(_ -> {})));
        for (byte[] export : List.of(
                changed(span -> span.addEvents(Span.Event.newBuilder().setName("exception"))),
                changed(span -> span.addLinks(Span.Link.newBuilder())),
                changed(span -> span.addAttributes(attribute("exception.type", text("IOException")))),
                changed(span -> span.addAttributes(attribute("gen_ai.system", text("a")))),
                changed(span -> span.addAttributes(attribute("traceway.capture.ids", text("a")))),
                changed(span -> span.addAttributes(attribute("traceway.is_stream", text("a")))),
                changed(span -> span.addAttributes(attribute("traceway.collection.source", text("diagnostic")))),
                changed(span -> span.addAttributes(attribute("tags", list("a")))),
                changed(span -> span.setSpanId(ByteString.EMPTY)),
                changed(Span.Builder::clearStartTimeUnixNano))) {
            assertNull(readInPlace(export));
        }
    }

    @Test
    void leavesSpansThatMatterToOneAnother() throws Exception {
        ByteString first = request(1).getSpanId();
        assertNull(readInPlace(export(request(1), request(2).setParentSpanId(first))));
        assertNotNull(readInPlace(export(request(1), request(2).setParentSpanId(request(3).getSpanId()))));
        assertNotNull(readInPlace(export(request(1), request(2).setParentSpanId(first).setFlags(0x300))));

        Span.Builder healthcheck = request(1).setAttributes(0, attribute("http.route", text("/health")));
        assertEquals(List.of(List.of(), List.of(), List.of(), 1), readInPlace(export(healthcheck)));
        assertNull(readInPlace(export(healthcheck, request(2))));
        assertNull(readInPlace(export(request(2), healthcheck)));
    }

    /** Some encoders write numbers that are 0, and texts without a character. */
    @Test
    void storesTheSpanAsTheLibraryWritesIt() throws InvalidProtocolBufferException {
        byte[] span = request(1).build().toByteArray();
        byte[] sent = ByteString.copyFrom(span).concat(ByteString.copyFrom(new byte[] {10 << 3, 0, 3 << 3 | 2, 0})).toByteArray();
        Spans rows = new Spans();
        assertNotNull(PlainSpans.read(PROJECT, wrapped(wrapped(wrapped(sent, 2), 2), 1), rows, new Endpoints()));
        assertTrue(rows.rows.getFirst().contains(HexFormat.of().formatHex(span)));
    }

    private static byte[] wrapped(byte[] message, int field) {
        return ByteString.copyFrom(new byte[] {(byte) (field << 3 | 2), (byte) message.length})
                .concat(ByteString.copyFrom(message))
                .toByteArray();
    }
}
