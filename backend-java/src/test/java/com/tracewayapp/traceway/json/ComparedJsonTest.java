package com.tracewayapp.traceway.json;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The expected texts are what Go's {@code json.Marshal} writes. */
class ComparedJsonTest {
    @Test
    void escapesLikeGo() {
        assertEquals("[\"\\u003ca\\u0026b\\u003e\",\"é \\\"\\\\ \\u2028\\n\\t\\b\\f\\u001b\"]",
                ComparedJson.text(List.of("<a&b>", "é \"\\ \u2028\n\t\b\f\u001b")));
        assertEquals("{\"\\u003ck\\u003e\":\"v\"}", ComparedJson.text(Map.of("<k>", "v")));
    }

    /** Maps of strings have a writer of their own. */
    @Test
    void writesMapsOfStringsTheSame() {
        Map<String, String> fields = new HashMap<>();
        for (char c = 0; c < 0x2100; c++) {
            fields.put(c + "key", "a" + c + c + "\ud83d\ude80");
        }
        fields.put("none", null);
        assertEquals(ComparedJson.text((Object) fields), ComparedJson.text(fields));
        assertEquals("{}", ComparedJson.text(Map.<String, String>of()));
    }

    @Test
    void writesNumbersLikeGo() {
        assertEquals("[2,0.1,-0,123456789,0.000001,1e-7,1.234e-10,-1.5e+300,1e+21,999999999999999900000,5e-324]", ComparedJson.text(
                List.of(2.0, 0.1, -0.0, 123456789.0, 1e-6, 1e-7, 1.234e-10, -1.5e300, 1e21, 999999999999999900000.0, 5e-324)));
        assertEquals("[5,true]", ComparedJson.text(List.of(5L, true)));
        assertThrows(IllegalArgumentException.class, () -> ComparedJson.text(List.of(Double.NaN)));
    }

    @Test
    void leavesTheJsonOfTheApiAlone() {
        ComparedJson.text(1.0);
        assertEquals("\"<\"", Json.encodeString("<"));
    }
}
