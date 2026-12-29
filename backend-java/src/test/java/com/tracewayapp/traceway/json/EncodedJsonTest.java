package com.tracewayapp.traceway.json;

import com.tracewayapp.traceway.util.TextPairs;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EncodedJsonTest {
    private static final List<String> TEXTS = List.of("", "a", "b", "http.route", "/users/{id}", "say \"hi\"",
            "C:\\temp\\file.txt",
            "a line\nand\tanother", "\u0001\u001f", "a < b && c > d", "caf\u00e9", "\u2028", "\ud83d\ude00 is a smile", "\uffee",
            "exactly8", "exactly8 and 9", "a longer text without anything to escape in it");

    private static TextPairs pairs(Map<String, String> map) {
        TextPairs pairs = new TextPairs(0);
        map.forEach((key, value) -> pairs.add(key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8)));
        return pairs;
    }

    @Test
    void writesMapsAsTheMapperDoes() {
        Random random = new Random(1);
        for (int i = 0; i < 20_000; i++) {
            Map<String, String> map = new LinkedHashMap<>();
            for (int j = random.nextInt(5); j > 0; j--) {
                map.put(TEXTS.get(random.nextInt(TEXTS.size())), TEXTS.get(random.nextInt(TEXTS.size())));
            }
            EncodedJson encoded = EncodedJson.of(pairs(map));
            assertEquals(Json.encodeString(map), encoded.toString());
            assertEquals("[" + Json.encodeString(map) + "]", Json.encodeString(List.of(encoded)));
        }
    }

    @Test
    void goesIntoAnAnswerThatIsLongerThanTheBufferOfTheGenerator() {
        EncodedJson encoded = EncodedJson.of(pairs(Map.of("a", "b".repeat(100_000))));
        assertEquals("[" + String.join(",", Collections.nCopies(30, encoded.toString())) + "]",
                Json.encodeString(Collections.nCopies(30, encoded)));
    }

    @Test
    void writesStoredTextCompact() {
        assertEquals("{\"a\":\"b c\"}", EncodedJson.of(new RawJson("{ \"a\": \"b c\" }")).toString());
        assertEquals("null", EncodedJson.of(new RawJson("")).toString());
    }
}
