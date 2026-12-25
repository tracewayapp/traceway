package com.tracewayapp.traceway.repositories.telemetry;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnTelemetryStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.ServiceMap;
import com.tracewayapp.traceway.models.telemetry.TraceSummary;
import com.tracewayapp.traceway.models.telemetry.search.TraceSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scenarios of {@code otel_span_organization_test.go} over the service map and the trace list. */
@OnTelemetryStores
class ServiceMapsTest {
    private static final int SERVER = 2;
    private static final int CLIENT = 3;
    private static final int PRODUCER = 4;
    private static final int CONSUMER = 5;
    private static final Map<String, String> NOTHING = Map.of();

    private final UUID web = UUID.randomUUID();
    private final UUID api = UUID.randomUUID();
    private final UUID jobs = UUID.randomUUID();
    private final UUID stranger = UUID.randomUUID();
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    private final SpanScope scope = new SpanScope(List.of(web, api, jobs), now.minusSeconds(3600), now);
    private final List<SpanWrite> spans = new ArrayList<>();
    private final Storage storage;
    private TelemetryDatabase database;

    ServiceMapsTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open(@TempDir Path dir) {
        database = new TelemetryDatabase(dir, storage);
    }

    @AfterEach
    void close() {
        database.close();
    }

    private static String trace() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** What a span failed with; empty when it did not say, null when it did not fail. */
    private String add(UUID project, String trace, String parent, String service, String name, int kind, long startMillis,
            long millis, Map<String, String> attributes, String failure) {
        String id = trace().substring(0, 16);
        Instant start = now.minusSeconds(600).plusMillis(startMillis);
        Span.Builder source = Span.newBuilder().setTraceId(ByteString.fromHex(trace)).setSpanId(ByteString.fromHex(id))
                .setParentSpanId(ByteString.fromHex(parent)).setName(name).setKindValue(kind)
                .setStartTimeUnixNano(SpanTimes.toNanos(start)).setEndTimeUnixNano(SpanTimes.toNanos(start.plusMillis(millis)));
        attributes.forEach((key, value) -> source.addAttributes(KeyValue.newBuilder().setKey(key)
                .setValue(AnyValue.newBuilder().setStringValue(value))));
        if (failure != null) {
            source.setStatus(Status.newBuilder().setCode(Status.StatusCode.STATUS_CODE_ERROR).setMessage(failure));
        }
        spans.add(new SpanWrite(project, trace, id, parent, name, start, Duration.ofMillis(millis).toNanos(), kind,
                failure == null ? 0 : 2, service, "", null, source.build(), null));
        return id;
    }

    private String add(UUID project, String service, String name, int kind, long startMillis, long millis,
            Map<String, String> attributes) {
        String trace = trace();
        add(project, trace, "", service, name, kind, startMillis, millis, attributes, null);
        return trace;
    }

    /**
     * One request through the browser, the API and the worker: a database call, a card provider known only by its URL, and a
     * message the worker picks up.
     */
    private String checkout(long start, boolean cardFails) {
        String trace = trace();
        String click = add(web, trace, "", "shop", "POST /checkout", CLIENT, start, 400, Map.of("server.address", "api.test"), null);
        String serve = add(api, trace, click, "api", "POST /checkout", SERVER, start + 20, 300, NOTHING, cardFails ? "" : null);
        add(api, trace, serve, "api", "INSERT orders", CLIENT, start + 30, 10,
                Map.of("db.system.name", "postgresql", "server.address", "pg.test", "db.namespace", "orders"), null);
        add(api, trace, serve, "api", "POST", CLIENT, start + 50, 100, Map.of("url.full", "https://cards.test/v1/charges?id=1"),
                cardFails ? "card declined" : null);
        String publish = add(api, trace, serve, "api", "orders publish", PRODUCER, start + 200, 5, queue("orders"), null);
        add(jobs, trace, publish, "worker", "orders process", CONSUMER, start + 250, 900, NOTHING, null);
        return trace;
    }

    private static Map<String, String> queue(String name) {
        return Map.of("messaging.system", "kafka", "messaging.destination.name", name);
    }

    private void store() {
        database.parts.get(SpanRepository.class).insertNative(spans);
    }

    private ServiceMaps maps() {
        return database.parts.get(ServiceMaps.class);
    }

    private static List<String> nodes(ServiceMap map) {
        return map.nodes().stream().map(node -> "%s %s %s calls=%d errors=%d roots=%d".formatted(node.kind().text(), node.system(),
                node.name(), node.calls(), node.errors(), node.roots())).sorted().toList();
    }

    private static List<String> edges(ServiceMap map) {
        Map<String, String> names = map.nodes().stream().collect(Collectors.toMap(ServiceMap.Node::id, ServiceMap.Node::name));
        return map.edges().stream().map(edge -> "%s > %s calls=%d errors=%d avg=%.0f".formatted(names.get(edge.from()),
                names.get(edge.to()), edge.calls(), edge.errors(), edge.avgMs())).sorted().toList();
    }

    @Test
    void drawsWhatTheServicesCalled() {
        checkout(0, false);
        checkout(1000, true);
        // A consumer whose producer passed no context still hangs on the queue, and a second service "api" is another one.
        add(jobs, "mailer", "orders process", CONSUMER, 0, 50, queue("invoices"));
        add(api, "api", "invoices publish", PRODUCER, 0, 1, queue("invoices"));
        add(jobs, "api", "GET /health", SERVER, 0, 1, NOTHING);
        // Only the consumers of this queue are traced.
        add(jobs, "mailer", "receipts process", CONSUMER, 0, 50, queue("receipts"));
        // Nothing says where this call went, so it is no connection.
        add(jobs, "worker", "call", CLIENT, 0, 1, NOTHING);
        add(stranger, "stranger", "GET /", SERVER, 0, 1, NOTHING);
        add(api, "long ago", "GET /", SERVER, Duration.ofHours(-3).toMillis(), 1, NOTHING);
        store();
        ServiceMap map = maps().read(scope);
        assertEquals(Stream.of(
                "service  shop calls=2 errors=0 roots=2",
                "service  api calls=3 errors=1 roots=1",
                "service  api calls=1 errors=0 roots=1",
                "service  worker calls=3 errors=0 roots=1",
                "service  mailer calls=2 errors=0 roots=2",
                "database postgresql pg.test calls=2 errors=0 roots=0",
                "host  cards.test calls=2 errors=1 roots=0",
                "queue kafka invoices calls=1 errors=0 roots=0",
                "queue kafka receipts calls=1 errors=0 roots=0").sorted().toList(), nodes(map));
        assertEquals(Stream.of(
                "shop > api calls=2 errors=1 avg=300",
                "api > worker calls=2 errors=0 avg=900",
                "api > pg.test calls=2 errors=0 avg=10",
                "api > cards.test calls=2 errors=1 avg=100",
                "api > invoices calls=1 errors=0 avg=1",
                "invoices > mailer calls=1 errors=0 avg=50",
                "receipts > mailer calls=1 errors=0 avg=50").sorted().toList(), edges(map));
        assertEquals(1, map.sampledShare());
        assertFalse(map.truncated());
        assertEquals(400, map.nodes().stream().filter(node -> node.name().equals("shop")).findFirst().orElseThrow().p95Ms(), 12);
        assertEquals(new ServiceMap(List.of(), List.of(), 1, false), maps().read(new SpanScope(List.of(), now, now)));
    }

    @Test
    void drawsOneTraceWithItsSpans() {
        String trace = checkout(0, true);
        checkout(1000, false);
        store();
        ServiceMap map = maps().ofTrace(new SpanScope(scope.projectIds(), now.minus(Window.TRACE), now.plus(Window.TRACE)), trace);
        assertEquals(Stream.of(
                "shop > api calls=1 errors=1 avg=300",
                "api > worker calls=1 errors=0 avg=900",
                "api > pg.test calls=1 errors=0 avg=10",
                "api > cards.test calls=1 errors=1 avg=100").sorted().toList(), edges(map));
        Set<String> ids = spans.stream().filter(span -> span.traceId().equals(trace)).map(SpanWrite::spanId).collect(Collectors.toSet());
        map.edges().forEach(edge -> assertTrue(ids.contains(edge.spanId()), edge.toString()));
    }

    @Test
    void samplesWholeTraces() {
        int requests = 400;
        for (int i = 0; i < requests; i++) {
            checkout(i, false);
        }
        store();
        ServiceMap map = maps().read(scope, spans.size() / 2);
        assertEquals(0.5, map.sampledShare());
        assertEquals(5, map.nodes().size());
        assertEquals(4, map.edges().size());
        Map<String, Long> calls = map.nodes().stream().collect(Collectors.toMap(ServiceMap.Node::name, ServiceMap.Node::calls));
        assertEquals(calls.get("shop"), calls.get("api"), "a kept trace is kept in every service");
        assertEquals(calls.get("api"), calls.get("worker"));
        assertEquals(requests, calls.get("shop"), requests * 0.3, "counts are scaled back up");
    }

    /** What a search changes about one that finds everything. */
    private record Search(boolean across, UUID through, String text, String service, String traceId, Boolean failed, long minSeconds,
            long maxSeconds, boolean slowestFirst) {
        private static final Search ALL = new Search(false, null, "", "", "", null, 0, 0, false);

        private TraceSearch toSearch() {
            return new TraceSearch(across, through, text, service, traceId, failed, Duration.ofSeconds(minSeconds).toNanos(),
                    Duration.ofSeconds(maxSeconds).toNanos(), slowestFirst);
        }
    }

    private void finds(List<String> expected, Search search) {
        Page<TraceSummary> found = list(search, new Page.Request(1, 20));
        assertEquals(expected, found.rows().stream().map(TraceSummary::traceId).toList(), search.toString());
        assertEquals(expected.size(), found.total());
    }

    private Page<TraceSummary> list(Search search, Page.Request page) {
        return database.parts.get(TraceLists.class).search(scope, search.toSearch(), page);
    }

    @Test
    void listsTraces() {
        String first = checkout(0, true);
        String second = checkout(60_000, false);
        String alone = add(api, "api", "GET /health", SERVER, 120_000, 3000, NOTHING);
        // A trace that is only shared with a project of someone else does not pass through two of these.
        String foreign = trace();
        String parent = add(stranger, foreign, "", "stranger", "GET /", SERVER, 180_000, 1000, NOTHING, null);
        add(api, foreign, parent, "api", "GET /shared", SERVER, 180_000, 1000, NOTHING, null);
        store();

        finds(List.of(foreign, alone, second, first), Search.ALL);
        finds(List.of(second, first), new Search(true, null, "", "", "", null, 0, 0, false));
        finds(List.of(second, first), new Search(false, jobs, "", "", "", null, 0, 0, false));
        finds(List.of(first), new Search(false, null, "", "", "", true, 0, 0, false));
        finds(List.of(foreign, alone, second), new Search(false, null, "", "", "", false, 0, 0, false));
        finds(List.of(alone), new Search(false, null, "HEALTH", "", "", null, 0, 0, false));
        finds(List.of(), new Search(false, null, "INSERT", "", "", null, 0, 0, false));
        finds(List.of(second, first), new Search(true, null, "", "worker", "", null, 0, 0, false));
        finds(List.of(first), new Search(false, null, "", "", first, null, 0, 0, false));
        finds(List.of(alone), new Search(false, null, "", "", "", null, 2, 0, false));
        finds(List.of(foreign, second, first), new Search(false, null, "", "", "", null, 0, 2, false));
        assertEquals(alone, list(new Search(false, null, "", "", "", null, 0, 0, true), new Page.Request(1, 20)).rows()
                .getFirst().traceId());
        Page<TraceSummary> secondPage = list(Search.ALL, new Page.Request(2, 3));
        assertEquals(List.of(first), secondPage.rows().stream().map(TraceSummary::traceId).toList());
        assertEquals(4, secondPage.total());

        TraceSummary trace = secondPage.rows().getFirst();
        assertEquals(new TraceSummary(first, now.minusSeconds(600), 1150, "POST /checkout", web, 6,
                new TraceSummary.Failure(api, "api", "card declined"),
                List.of(new TraceSummary.Part(web, "shop", 0, 400, 1, 0), new TraceSummary.Part(api, "api", 20, 320, 4, 2),
                        new TraceSummary.Part(jobs, "worker", 250, 1150, 1, 0))), trace);
    }

    @Test
    void namesTheOtherSideOfACall() {
        assertEquals(new ServiceMapTarget.Dependency(ServiceMap.Kind.DATABASE, "postgresql", "orders"),
                new ServiceMapTarget("postgresql", "orders", "", "", "localhost", "", "").dependency().orElseThrow());
        assertEquals("localhost", new ServiceMapTarget("redis", "", "", "", "localhost", "", "").dependency().orElseThrow().name());
        assertEquals("kafka", new ServiceMapTarget("", "", "kafka", "", "", "", "").dependency().orElseThrow().name());
        assertEquals("cards.test", new ServiceMapTarget("", "", "", "", "", "", "https://cards.test:8443").dependency().orElseThrow()
                .name());
        assertEquals("cards", new ServiceMapTarget("", "", "", "", "10.0.0.1", "cards", "").dependency().orElseThrow().name());
        assertTrue(new ServiceMapTarget("", "", "", "", "", "", "").dependency().isEmpty());
    }
}
