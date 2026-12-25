package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.SpanGraph;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scenarios of {@code shared/otel_span_test.go}. */
class SpanGraphsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final String TRACE = "0102030405060708090a0b0c0d0e0f10";
    private static final String ROOT = "aaaaaaaaaaaaaaa1";
    private static final String CHILD = "aaaaaaaaaaaaaaa2";

    private SpanGraphs graphs;

    /** A store that answers the topology and the attributes with these. */
    private void store(Function<List<SpanLookup>, List<Span>> topology, Function<List<String>, Map<String, SpanAttributes>> attributes) {
        graphs = new SpanGraphs((SpanReads) Proxy.newProxyInstance(SpanReads.class.getClassLoader(),
                new Class<?>[] {SpanReads.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "topology" -> topology.apply(cast(args[0]));
                    case "attributes" -> attributes.apply(List.copyOf(SpanGraphsTest.<Collection<String>>cast(args[1])));
                    case "isReadLimit" -> false;
                    default -> throw new UnsupportedOperationException(method.getName());
                }));
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }

    private static SpanLookup lookup(UUID project, String trace, String span) {
        return new SpanLookup(project, trace, span, Instant.EPOCH, 0);
    }

    private static Span span(UUID project, String trace, String id, String parent) {
        return new Span(project, trace, id, parent, id, Instant.EPOCH, 0, Instant.EPOCH, 0, 0, "", "", null, false, "", "");
    }

    private static List<String> ids(SpanGraph graph) {
        return graph.spans().stream().map(Span::spanId).toList();
    }

    @Test
    void readsManyInBatches() {
        List<Integer> batches = new ArrayList<>();
        store(batch -> {
            batches.add(batch.size());
            return batch.stream().map(one -> span(PROJECT, one.traceId(), one.spanId(), "")).toList();
        }, ids -> Map.of());
        List<SpanLookup> lookups = IntStream.range(0, 101).mapToObj(i -> lookup(PROJECT, "%032x".formatted(i + 1), ROOT)).toList();
        assertEquals(101, graphs.under(lookups).size());
        assertEquals(List.of(100, 1), batches);
    }

    private SpanGraph child(Function<List<String>, Map<String, SpanAttributes>> attributes) {
        store(batch -> List.of(span(PROJECT, TRACE, ROOT, ""), span(PROJECT, TRACE, CHILD, ROOT)), attributes);
        return graphs.under(lookup(PROJECT, TRACE, ROOT));
    }

    @Test
    void isCompleteWithoutAnythingLeftOut() {
        SpanGraph graph = child(ids -> Map.of(ids.getFirst(), new SpanAttributes(Map.of("k", "v"), null, 9)));
        assertEquals(List.of(CHILD), ids(graph));
        assertEquals(new GraphStatus(GraphStatus.COMPLETE, List.of(), 0), graph.status());
        assertEquals(Map.of("k", "v"), graph.spans().getFirst().attributes());
    }

    @ParameterizedTest
    @ValueSource(strings = {GraphStatus.ATTRIBUTE_SIZE, GraphStatus.ATTRIBUTE_BUDGET, GraphStatus.ATTRIBUTES_UNAVAILABLE})
    void keepsTheTopologyWithoutAttributes(String reason) {
        SpanGraph graph = child(ids -> {
            if (reason.equals(GraphStatus.ATTRIBUTES_UNAVAILABLE)) {
                throw new DeadlineExceededException(null);
            }
            return Map.of(ids.getFirst(), SpanAttributes.omitted(reason));
        });
        assertTrue(graph.spans().getFirst().attributesOmitted());
        assertNull(graph.spans().getFirst().attributes());
        assertEquals(new GraphStatus(GraphStatus.PARTIAL, List.of(reason), 1), graph.status());
    }

    @Test
    void saysWhenTheTopologyCouldNotBeRead() {
        store(batch -> {
            throw new DeadlineExceededException(null);
        }, ids -> Map.of());
        assertEquals(SpanGraph.UNAVAILABLE, graphs.under(lookup(PROJECT, TRACE, ROOT)));
        store(batch -> {
            throw new IllegalStateException("missing column");
        }, ids -> Map.of());
        assertThrows(IllegalStateException.class, () -> graphs.under(lookup(PROJECT, TRACE, ROOT)));
    }

    @Test
    void readsNothingWithoutIds() {
        store(batch -> {
            throw new AssertionError("a lookup that names no trace must not read spans");
        }, ids -> Map.of());
        assertEquals(Map.of(), graphs.under(List.of(lookup(PROJECT, "", ""), lookup(PROJECT, TRACE, ""))));
    }

    /** A span whose parent never arrived shows under its trace's own root and nowhere else. */
    @Test
    void givesOrphansToTheirOwnRoot() {
        UUID other = UUID.randomUUID();
        String otherTrace = "1112131415161718191a1b1c1d1e1f20";
        store(batch -> List.of(span(PROJECT, TRACE, ROOT, ""), span(PROJECT, TRACE, CHILD, ROOT),
                span(PROJECT, TRACE, "aaaaaaaaaaaaaaa3", "00000000000000ff"),
                span(PROJECT, otherTrace, "bbbbbbbbbbbbbbb1", "00000000000000fe"),
                span(other, TRACE, "ccccccccccccccc1", "00000000000000fd")), ids -> Map.of());
        Map<SpanOwner, SpanGraph> found = this.graphs.under(List.of(lookup(PROJECT, TRACE, ROOT), lookup(PROJECT, TRACE, CHILD)));
        assertEquals(List.of(CHILD, "aaaaaaaaaaaaaaa3"), ids(found.get(new SpanOwner(PROJECT, TRACE, ROOT))));
        assertEquals(List.of(), ids(found.get(new SpanOwner(PROJECT, TRACE, CHILD))));
    }
}
