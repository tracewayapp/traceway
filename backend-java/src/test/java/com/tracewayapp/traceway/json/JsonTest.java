package com.tracewayapp.traceway.json;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonTest {
    record Item(int id, String name, @OmitEmpty String note, List<String> tags, Instant createdAt) {}

    record Request(String email, @Nullable String scope, Integer limit, boolean flag, List<String> paths) {}

    @Test
    void recordsKeepFieldOrderAndMapsAreSorted() {
        var item = new Item(1, "a", "", null, Instant.parse("2026-12-23T21:07:21.613897332Z"));
        assertEquals("{\"id\":1,\"name\":\"a\",\"tags\":null,\"createdAt\":\"2026-12-23T21:07:21.613897332Z\"}",
                Json.encodeString(item));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("z", 1);
        m.put("a", List.of());
        assertEquals("{\"a\":[],\"z\":1}", Json.encodeString(m));
        assertEquals("{\"error\":\"x\"}", Json.encodeString(Json.error("x")));
    }

    @Test
    void timesTrimTrailingZeros() {
        assertEquals("2026-12-23T21:07:21.6Z", Json.formatTime(Instant.parse("2026-12-23T21:07:21.600Z")));
        assertEquals("2026-12-23T21:07:21Z", Json.formatTime(Instant.parse("2026-12-23T21:07:21Z")));
        assertEquals("2026-12-23T21:07:21.000000001+02:00",
                Json.formatTime(OffsetDateTime.parse("2026-12-23T21:07:21.000000001+02:00")));
    }

    /** A client in Go, Swift or Kotlin refuses to read 5.0 or 1.2E7 into an integer. */
    @Test
    void wholeNumbersHaveNoFraction() {
        assertEquals("[0,1,-3,12345678,9007199254740991]", Json.encodeString(List.of(0.0, 1.0, -3.0, 12345678.0, 9007199254740991.0)));
        assertEquals("{\"v\":2.5}", Json.encodeString(Json.h("v", 2.5)));
        for (double value : new double[] {0.1 + 0.2, 1e21, 1.5e300, 1.234e-10, 5e-324, 123456789.25}) {
            assertEquals(value, Double.parseDouble(Json.encodeString(value)));
        }
        assertThrows(IllegalArgumentException.class, () -> Json.encode(Json.h("v", Double.NaN)));
        assertThrows(IllegalArgumentException.class, () -> Json.encode(Json.h("v", Double.POSITIVE_INFINITY)));
    }

    @Test
    void onlyEscapesWhatJsonHasTo() {
        assertEquals("\"<a> & é \\n\\u001B\\b\"", Json.encodeString("<a> & é \n\u001b\b"));
    }

    @Test
    void storedJsonIsCompactedOutsideItsStrings() {
        String compact = "{\"a b\":[1.50,\"x \\\" y\\\\\"],\"b\":null}";
        assertSame(compact, RawJson.compact(compact));
        assertEquals(compact, RawJson.compact(" { \"a b\" : [ 1.50,\n\t\"x \\\" y\\\\\" ] , \"b\":\r\nnull } "));
    }

    @Test
    void decodingIsLenient() throws Exception {
        Request r = Json.decode("{\"EMAIL\":\"x@y\",\"unknown\":1,\"flag\":true}", Request.class);
        assertEquals("x@y", r.email());
        assertNull(r.scope());
        assertNull(r.limit());
        assertNull(r.paths());
        Request empty = Json.decode("{\"email\":null,\"paths\":[]}", Request.class);
        assertEquals("", empty.email());
        assertEquals(new ArrayList<>(), empty.paths());
        assertThrows(Exception.class, () -> Json.decode("{\"limit\":\"5\"}", Request.class));
        assertThrows(Exception.class, () -> Json.decode("{\"limit\":5.5}", Request.class));
        assertThrows(Exception.class, () -> Json.decode("{\"email\":5}", Request.class));
        assertThrows(Exception.class, () -> Json.decode("{\"flag\":\"true\"}", Request.class));
        assertThrows(Exception.class, () -> Json.decode("{} x", Request.class));
    }

    @Test
    void timesAreStrictRfc3339() {
        assertEquals("2026-03-08T13:00:00.123456789Z",
                Json.formatTime(Json.parseTime("2026-03-08T14:00:00.12345678999+01:00").toInstant()));
        for (String bad : new String[] {"2026-03-08t14:00:00Z", "2026-03-08T14:00:00z", "2026-03-08 14:00:00Z", "2026-03-08T14:00Z",
                "2026-03-08T14:00:00+01", "2026-03-08T14:00:00", "2026-03-08", "2026-03-08T14:00:00123Z", "2026-02-30T00:00:00Z",
                "2026-03-08T24:00:00Z", ""}) {
            assertThrows(IllegalArgumentException.class, () -> Json.parseTime(bad), bad);
        }
    }
}
