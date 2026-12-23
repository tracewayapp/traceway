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
import static org.junit.jupiter.api.Assertions.assertThrows;

class GoJsonTest {
    record Item(int id, String name, @OmitEmpty String note, List<String> tags, Instant createdAt) {}

    record Request(String email, @Nullable String scope, Integer limit, boolean flag, List<String> paths) {}

    @Test
    void recordsKeepFieldOrderAndMapsAreSorted() {
        var item = new Item(1, "a", "", null, Instant.parse("2026-12-23T21:07:21.613897332Z"));
        assertEquals("{\"id\":1,\"name\":\"a\",\"tags\":null,\"createdAt\":\"2026-12-23T21:07:21.613897332Z\"}",
                GoJson.encodeString(item));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("z", 1);
        m.put("a", List.of());
        assertEquals("{\"a\":[],\"z\":1}", GoJson.encodeString(m));
        assertEquals("{\"error\":\"x\"}", GoJson.encodeString(GoJson.error("x")));
    }

    @Test
    void timesTrimTrailingZeros() {
        assertEquals("2026-12-23T21:07:21.6Z", GoJson.formatTime(Instant.parse("2026-12-23T21:07:21.600Z")));
        assertEquals("2026-12-23T21:07:21Z", GoJson.formatTime(Instant.parse("2026-12-23T21:07:21Z")));
        assertEquals("2026-12-23T21:07:21.000000001+02:00",
                GoJson.formatTime(OffsetDateTime.parse("2026-12-23T21:07:21.000000001+02:00")));
    }

    @Test
    void floatsFollowGo() {
        assertEquals("1", GoJson.formatFloat(1.0));
        assertEquals("0.1", GoJson.formatFloat(0.1));
        assertEquals("-0", GoJson.formatFloat(-0.0));
        assertEquals("100", GoJson.formatFloat(100));
        assertEquals("123456789", GoJson.formatFloat(123456789));
        assertEquals("1e+21", GoJson.formatFloat(1e21));
        assertEquals("1.5e+300", GoJson.formatFloat(1.5e300));
        assertEquals("1e-7", GoJson.formatFloat(1e-7));
        assertEquals("1.234e-10", GoJson.formatFloat(1.234e-10));
        assertEquals("0.000001", GoJson.formatFloat(1e-6));
        assertEquals("999999999999999900000", GoJson.formatFloat(999999999999999900000.0));
        assertEquals("0.30000000000000004", GoJson.formatFloat(0.1 + 0.2));
        assertEquals("{\"v\":2.5}", GoJson.encodeString(GoJson.h("v", 2.5)));
        assertThrows(IllegalArgumentException.class, () -> GoJson.encode(GoJson.h("v", Double.NaN)));
    }

    @Test
    void escapesLikeGin() {
        assertEquals("\"\\u003ca\\u003e \\u0026 \\u2028\\n\\u001b\\b\"", GoJson.encodeString("<a> & \u2028\n\u001b\b"));
        assertEquals("\"é\"", GoJson.encodeString("é"));
    }

    @Test
    void decodingIsLenientLikeGo() throws Exception {
        Request r = GoJson.decode("{\"EMAIL\":\"x@y\",\"unknown\":1,\"flag\":true}", Request.class);
        assertEquals("x@y", r.email());
        assertNull(r.scope());
        assertNull(r.limit());
        assertNull(r.paths());
        Request empty = GoJson.decode("{\"email\":null,\"paths\":[]}", Request.class);
        assertEquals("", empty.email());
        assertEquals(new ArrayList<>(), empty.paths());
        assertThrows(Exception.class, () -> GoJson.decode("{\"limit\":\"5\"}", Request.class));
        assertThrows(Exception.class, () -> GoJson.decode("{\"limit\":5.5}", Request.class));
        assertThrows(Exception.class, () -> GoJson.decode("{\"email\":5}", Request.class));
        assertThrows(Exception.class, () -> GoJson.decode("{\"flag\":\"true\"}", Request.class));
        assertThrows(Exception.class, () -> GoJson.decode("{} x", Request.class));
    }

    @Test
    void timesAreStrictRfc3339() {
        assertEquals("2026-03-08T13:00:00.123456789Z",
                GoJson.formatTime(GoJson.parseTime("2026-03-08T14:00:00.12345678999+01:00").toInstant()));
        for (String bad : new String[] {"2026-03-08t14:00:00Z", "2026-03-08T14:00:00z", "2026-03-08 14:00:00Z", "2026-03-08T14:00Z",
                "2026-03-08T14:00:00+01", "2026-03-08T14:00:00", "2026-03-08", "2026-03-08T14:00:00123Z", "2026-02-30T00:00:00Z",
                "2026-03-08T24:00:00Z", ""}) {
            assertThrows(IllegalArgumentException.class, () -> GoJson.parseTime(bad), bad);
        }
    }
}
