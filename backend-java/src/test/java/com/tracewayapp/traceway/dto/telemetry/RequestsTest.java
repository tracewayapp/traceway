package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.Json;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the requests hold {@code @JsonUnwrapped} is read as if its fields were their own. */
class RequestsTest {
    private static final Instant FROM = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void readsUnwrappedFieldsAtEveryDepth() {
        RootListRequest request = Json.decode("""
                {"fromDate": "2026-01-01T00:00:00Z", "toDate": "2026-01-02T01:00:00+01:00", "search": "a", "orderBy": "count",
                 "sortDirection": "asc", "pagination": {"page": 2, "pageSize": 10}, "rootFilter": "root"}""",
                RootListRequest.class);
        assertEquals(new Period(FROM, Instant.parse("2026-01-02T00:00:00Z")), request.list().period());
        assertEquals("a", request.list().search());
        assertEquals("root", request.rootFilter());
        assertEquals(10, request.list().page().offset());
    }

    @Test
    void aPeriodLeftOutFindsNothing() {
        ListRequest request = Json.decode("{\"toDate\": null}", ListRequest.class);
        assertEquals(new Period(Period.UNSET, Period.UNSET), request.period());
        assertEquals("", request.search());
        assertNull(request.pagination());
        assertTrue(new Period(FROM, null).isReversed());
    }

    @Test
    void aTimeThatIsNoneIsRefused() {
        assertThrows(JacksonException.class, () -> Json.decode("{\"fromDate\": \"yesterday\"}", ListRequest.class));
        assertThrows(JacksonException.class, () -> Json.decode("{\"fromDate\": 5}", SpanSearchRequest.class));
    }

    @Test
    void aRetiredSelectorIsSeenEvenAsNull() {
        LogListRequest request = Json.decode("{\"distributedTraceId\": null}", LogListRequest.class);
        assertNotNull(request.selection().distributedTraceId());
        assertNull(request.selection().excludeTraceId());
    }
}
