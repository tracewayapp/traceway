package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.db.clickhouse.TestTypes;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import com.tracewayapp.traceway.repositories.telemetry.SpanRow;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Spans and requests written into columns make the same blocks as those that are objects. */
class NativeSpanRowsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final long NOW = 1_790_000_000_000_000_000L;
    private static final long DAY = 86_400_000_000_000L;
    private static final String REPEATED = "LowCardinality(String)";
    private static final Map<String, String> SPAN_TYPES = Map.ofEntries(
            Map.entry("project_id", "UUID"), Map.entry("trace_id", "String"), Map.entry("span_id", "String"),
            Map.entry("parent_span_id", "String"), Map.entry("name", "String"), Map.entry("span_kind", "Int32"),
            Map.entry("status_code", "Int32"), Map.entry("status_message", "String"), Map.entry("service_name", REPEATED),
            Map.entry("scope_name", REPEATED), Map.entry("scope_version", REPEATED), Map.entry("start_time_unix_nano", "UInt64"),
            Map.entry("end_time_unix_nano", "UInt64"), Map.entry("duration", "Int64"), Map.entry("recorded_at", "DateTime"),
            Map.entry("trace_state", "String"), Map.entry("flags", "UInt32"), Map.entry("dropped_attributes_count", "UInt32"),
            Map.entry("dropped_events_count", "UInt32"), Map.entry("dropped_links_count", "UInt32"),
            Map.entry("resource_schema_url", REPEATED), Map.entry("scope_schema_url", REPEATED),
            Map.entry("span_attributes", "Map(LowCardinality(String), String)"), Map.entry("resource", REPEATED),
            Map.entry("scope", REPEATED), Map.entry("events", "String"), Map.entry("links", "String"),
            Map.entry("resource_pb", REPEATED), Map.entry("scope_pb", REPEATED), Map.entry("span_pb", "String"));
    private static final Map<String, String> ENDPOINT_TYPES = Map.ofEntries(
            Map.entry("id", "UUID"), Map.entry("project_id", "UUID"), Map.entry("endpoint", REPEATED),
            Map.entry("duration", "Int64"), Map.entry("recorded_at", "DateTime64(6)"), Map.entry("status_code", "Int16"),
            Map.entry("body_size", "Int32"), Map.entry("client_ip", "String"), Map.entry("attributes", "String"),
            Map.entry("app_version", REPEATED), Map.entry("server_name", REPEATED), Map.entry("trace_id", "String"),
            Map.entry("span_id", "String"), Map.entry("parent_span_id", "String"), Map.entry("is_stream", "UInt8"),
            Map.entry("is_root", "UInt8"));

    private final Random random = new Random(1);
    private final RandomTexts texts = new RandomTexts(random);
    private final NativeSpanRows.Columns spanColumns = new NativeSpanRows.Columns(
            new NativeBlock(ClickHouseSpanRepository.INSERT, TestTypes.of(SPAN_TYPES)));
    private final NativeEndpointRows.Columns endpointColumns = new NativeEndpointRows.Columns(
            new NativeBlock(ClickHouseEndpointRepository.INSERT, TestTypes.of(ENDPOINT_TYPES)));
    private final List<SpanRow> spans = new ArrayList<>();
    private final List<Endpoint> endpoints = new ArrayList<>();

    NativeSpanRowsTest() throws NativeBlock.OtherTypeException {}

    private byte[] id(int size) {
        byte[] id = new byte[size];
        random.nextBytes(id);
        return id;
    }

    private static KeyValue attribute(String key, String value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
    }

    private SpanContext context() {
        return new SpanContext(ResourceSpans.newBuilder().setSchemaUrl(texts.text(5))
                .setResource(Resource.newBuilder().addAttributes(attribute("a", texts.text(5)))).build(),
                ScopeSpans.newBuilder().setSchemaUrl(texts.text(5)).setScope(InstrumentationScope.newBuilder()
                        .setName(texts.text(5)).setVersion(texts.text(5))).build());
    }

    private void fill(SpanRows.Row row, Map<String, String> attributes) {
        row.traceId.set(id(16), 0, 16);
        row.spanId.set(id(8), 0, 8);
        row.parentSpanId.set(id(8), 0, random.nextInt(2) * 8);
        row.name.set(texts.text(100));
        row.kind = random.nextInt(6);
        row.statusCode = random.nextInt(3);
        row.statusMessage.set(texts.text(10));
        row.start = NOW - (long) (random.nextDouble() * 3 * DAY);
        row.end = row.start + random.nextInt();
        row.traceState.set(texts.text(5));
        row.flags = random.nextInt();
        row.droppedAttributes = random.nextInt(1000);
        row.droppedEvents = random.nextInt(1000);
        row.droppedLinks = random.nextInt(1000);
        texts.fill(row.attributes, attributes);
    }

    private static Span span(SpanRows.Row row, Map<String, String> attributes) {
        Span.Builder span = Span.newBuilder().setTraceId(ByteString.copyFrom(row.traceId.bytes()))
                .setSpanId(ByteString.copyFrom(row.spanId.bytes()))
                .setParentSpanId(ByteString.copyFrom(row.parentSpanId.bytes(), 0, row.parentSpanId.length()))
                .setName(row.name.toString()).setKindValue(row.kind).setStartTimeUnixNano(row.start).setEndTimeUnixNano(row.end)
                .setStatus(Status.newBuilder().setCodeValue(row.statusCode).setMessage(row.statusMessage.toString()))
                .setTraceState(row.traceState.toString()).setFlags(row.flags).setDroppedAttributesCount(row.droppedAttributes)
                .setDroppedEventsCount(row.droppedEvents).setDroppedLinksCount(row.droppedLinks);
        attributes.forEach((key, value) -> span.addAttributes(attribute(key, value)));
        return span.build();
    }

    private void compare(int scopes, int perScope, int differentKeys) throws Exception {
        spans.clear();
        endpoints.clear();
        spanColumns.block().clear();
        endpointColumns.block().clear();
        NativeSpanRows spanRows = new NativeSpanRows(null, spanColumns, PROJECT);
        NativeEndpointRows endpointRows = new NativeEndpointRows(null, endpointColumns, PROJECT);
        SpanRows.Row row = new SpanRows.Row();
        EndpointRows.Row request = new EndpointRows.Row();
        for (int i = 0; i < scopes; i++) {
            SpanContext context = context();
            String service = texts.text(5);
            String version = texts.text(5);
            spanRows.in(context, service);
            endpointRows.in(version, service);
            List<Map<String, String>> attributeSets = new ArrayList<>();
            for (int j = 0; j < 12; j++) {
                Map<String, String> set = texts.map(differentKeys);
                attributeSets.add(set == null ? Map.of() : set);
            }
            for (int j = random.nextInt(perScope + 1); j > 0; j--) {
                Map<String, String> attributes = attributeSets.get(random.nextInt(random.nextInt(11) + 1));
                fill(row, attributes);
                Span span = span(row, attributes);
                byte[] payload = span.toByteArray();
                row.payload.set(payload, 0, payload.length);
                spanRows.add(row);
                String traceId = HexFormat.of().formatHex(row.traceId.bytes());
                String spanId = HexFormat.of().formatHex(row.spanId.bytes());
                String parentId = HexFormat.of().formatHex(row.parentSpanId.bytes(), 0, row.parentSpanId.length());
                spans.add(SpanRow.of(new SpanWrite(PROJECT, traceId, spanId, parentId, span.getName(),
                        SpanTimes.toInstant(row.start), row.duration(), row.kind, row.statusCode, service,
                        context.scopeName(), null, span, context)));
                if (random.nextBoolean()) {
                    request.id = UUID.randomUUID();
                    request.endpoint.set(texts.text(10));
                    request.statusCode = (short) random.nextInt();
                    request.bodySize = random.nextInt();
                    request.clientIp.set(texts.text(10));
                    request.isStream = random.nextBoolean();
                    endpointRows.add(request, row);
                    endpoints.add(new Endpoint(request.id, PROJECT, request.endpoint.toString(), row.duration(),
                            SpanTimes.toInstant(row.start), request.statusCode, request.bodySize, request.clientIp.toString(),
                            attributes, version, service, traceId, spanId, parentId, request.isStream, parentId.isEmpty()));
                }
            }
        }
        assertEquals(spans.size(), spanRows.count());
        assertEquals(endpoints.size(), endpointRows.count());
        if (!endpoints.isEmpty()) {
            assertArrayEquals(ClickHouseSpanRepository.INSERT.encode(TestTypes.of(SPAN_TYPES), spans,
                    ClickHouseSpanRepository::values).bytes(), spanRows.toInsertBlock().bytes());
            assertArrayEquals(ClickHouseEndpointRepository.INSERT.encode(TestTypes.of(ENDPOINT_TYPES), endpoints,
                    ClickHouseEndpointRepository::values).bytes(), endpointRows.toInsertBlock().bytes());
        }
    }

    @Test
    void makesTheSameBlocks() throws Exception {
        for (int i = 0; i < 300; i++) {
            compare(1 + random.nextInt(4), 1 + random.nextInt(40), 1 + random.nextInt(30));
        }
        compare(2, 3000, 10_000);
    }
}
