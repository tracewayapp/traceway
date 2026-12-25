package com.tracewayapp.traceway.services.moveover;

import com.tracewayapp.traceway.models.moveover.LegacyException;
import com.tracewayapp.traceway.models.moveover.LegacySpan;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.trace.v1.Span.SpanKind;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Go's TestMoveOverIds and the mapping half of TestMoveOverNilIdsGetStandIns. */
class LegacyMapperTest {
    private static final UUID TRACE = UUID.fromString("01020304-0506-0708-090a-0b0c0d0e0f10");
    private static final UUID BROWSER = UUID.fromString("a1a2a3a4-a5a6-a7a8-a9aa-abacadaeaf00");
    private static final String TRACE_HEX = "0102030405060708090a0b0c0d0e0f10";
    private static final String BROWSER_HEX = "a1a2a3a4a5a6a7a8a9aaabacadaeaf00";
    private static final String NO_ID = "0".repeat(32);
    private static final UUID RUN = UUID.randomUUID();
    private static final UUID PROJECT = UUID.randomUUID();
    private static final Instant RECORDED = Instant.parse("2026-09-01T12:00:00Z");

    private static UUID padded(int repeated) {
        return new UUID(0, repeated * 0x0101010101010101L);
    }

    private static Map<String, String> sent(String traceId) {
        return Map.of(LegacyMapper.TRACE_ID_ATTRIBUTE, traceId);
    }

    @Test
    void traceIds() {
        String run = LegacyMapper.hex(RUN);
        assertEquals(TRACE_HEX, LegacyMapper.traceId(sent(TRACE_HEX), TRACE.toString(), TRACE));
        assertEquals(TRACE_HEX, LegacyMapper.traceId(sent(TRACE_HEX), BROWSER.toString(), TRACE), "the sent id wins over the browser's");
        assertEquals(TRACE_HEX, LegacyMapper.traceId(null, TRACE.toString(), padded(7)));
        assertEquals(TRACE_HEX, LegacyMapper.traceId(sent(NO_ID), TRACE.toString(), RUN));
        assertEquals(TRACE_HEX, LegacyMapper.traceId(sent(TRACE_HEX), Uuids.NIL.toString(), RUN));
        for (String distributed : new String[] {"", "not-a-uuid", Uuids.NIL.toString(), NO_ID}) {
            assertEquals(run, LegacyMapper.traceId(null, distributed, RUN), distributed);
        }
        assertEquals(run, LegacyMapper.traceId(sent(NO_ID), Uuids.NIL.toString(), RUN));
    }

    @Test
    void spanIds() {
        assertEquals("abababababababab", LegacyMapper.spanId(padded(0xab).toString()));
        assertEquals(LegacyMapper.hex(RUN), LegacyMapper.spanId(RUN.toString()));
        assertEquals("", LegacyMapper.spanId(""));
        assertEquals("", LegacyMapper.spanId(Uuids.NIL.toString()));
    }

    private static Task task(UUID id, String traceId, String spanId, Map<String, String> attributes) {
        return new Task(id, PROJECT, "settle", Duration.ofMinutes(1).toNanos(), RECORDED, "", attributes, "", "", traceId, spanId, "", true);
    }

    @Test
    void anOtelTaskMovesToItsStart() {
        var moved = LegacyMapper.task(task(padded(5), TRACE.toString(), padded(5).toString(),
                Map.of(LegacyMapper.TRACE_ID_ATTRIBUTE, TRACE_HEX, "messaging.system", "kafka")));
        assertEquals(TRACE_HEX, moved.entity().traceId());
        assertEquals("0505050505050505", moved.entity().spanId());
        assertEquals(RECORDED.minusSeconds(60), moved.entity().recordedAt());
        assertEquals(Map.of("messaging.system", "kafka"), moved.entity().attributes());
        assertEquals(moved.entity().spanId(), moved.span().spanId());
        assertEquals(moved.entity().recordedAt(), moved.span().startTime());
        assertEquals(SpanKind.SPAN_KIND_CONSUMER_VALUE, moved.span().spanKind());
    }

    @Test
    void aNativeTaskWasRecordedAtItsStartAlready() {
        var moved = LegacyMapper.task(task(RUN, "", "", Map.of()));
        assertEquals(LegacyMapper.hex(RUN), moved.entity().spanId());
        assertEquals(LegacyMapper.hex(RUN), moved.entity().traceId());
        assertEquals(RECORDED, moved.entity().recordedAt());
        assertEquals(SpanKind.SPAN_KIND_INTERNAL_VALUE, moved.span().spanKind());
    }

    private static OwnerIndex owners() {
        OwnerIndex owners = new OwnerIndex();
        owners.add(PROJECT, TRACE, new OwnerIndex.Owner("f".repeat(32), "f1f1f1f1f1f1f1f1", "yesterday", RECORDED.minus(Duration.ofHours(20))));
        owners.add(PROJECT, TRACE, new OwnerIndex.Owner(TRACE_HEX, "e1e1e1e1e1e1e1e1", "gateway", RECORDED));
        return owners;
    }

    private static ExceptionStackTrace exception(String ownerId, String type, String distributed) {
        return LegacyMapper.exception(new LegacyException(new ExceptionStackTrace(UUID.randomUUID(), PROJECT, ownerId, "", type, "hash",
                "Error", RECORDED.plusSeconds(1), Map.of(), "", "", false, null), distributed), owners());
    }

    private static void assertPlace(ExceptionStackTrace row, String traceId, String spanId, String type) {
        assertEquals(traceId, row.traceId());
        assertEquals(spanId, row.spanId());
        assertEquals(type, row.traceType());
    }

    @Test
    void exceptionsLandOnTheNearestOwner() {
        assertPlace(exception(TRACE.toString(), "endpoint", BROWSER.toString()), TRACE_HEX, "e1e1e1e1e1e1e1e1", "endpoint");
        assertPlace(exception(BROWSER.toString(), "task", ""), BROWSER_HEX, "", "");
        assertPlace(exception("", "endpoint", BROWSER.toString()), BROWSER_HEX, "", "");
        assertPlace(exception(Uuids.NIL.toString(), "endpoint", ""), "", "", "");
    }

    private static LegacySpan span(UUID id, UUID owner, String parent) {
        return new LegacySpan(PROJECT, id, owner, parent, "child", RECORDED, 0, RECORDED, Map.of());
    }

    @Test
    void spansTakeTheTraceOfTheirOwner() {
        var child = LegacyMapper.span(span(padded(9), TRACE, padded(8).toString()), owners());
        assertEquals(TRACE_HEX, child.traceId());
        assertEquals("0909090909090909", child.spanId());
        assertEquals("0808080808080808", child.parentSpanId());
        assertEquals("gateway", child.serviceName());

        var nativeChild = LegacyMapper.span(span(UUID.randomUUID(), RUN, ""), owners());
        assertEquals(LegacyMapper.hex(RUN), nativeChild.traceId());
        assertEquals(LegacyMapper.hex(RUN), nativeChild.parentSpanId());

        var lost = LegacyMapper.span(span(Uuids.NIL, Uuids.NIL, Uuids.NIL.toString()), new OwnerIndex());
        assertNotEquals(NO_ID, lost.traceId());
        assertEquals(lost.traceId(), lost.parentSpanId());
        assertNotEquals("", lost.spanId());
    }

    @Test
    void theNilIdGetsAStandInPerRow() {
        UUID first = LegacyMapper.id(Uuids.NIL, PROJECT, RECORDED, 1, "GET /nil");
        assertEquals(first, LegacyMapper.id(Uuids.NIL, PROJECT, RECORDED, 1, "GET /nil"));
        assertNotEquals(first, LegacyMapper.id(Uuids.NIL, PROJECT, RECORDED.plusSeconds(1), 1, "GET /nil"));
        assertEquals(5, first.version());
        assertEquals(RUN, LegacyMapper.id(RUN, PROJECT, RECORDED, 1, "GET /nil"));
    }
}
