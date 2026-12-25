package com.tracewayapp.traceway.services.sso;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The encodings are those of Go's {@code gob.NewEncoder(w).Encode(value)}. */
class GobTest {
    private static final String TEXT = "060c0003494437";
    private static final String MAP = "0d7f040102ff800001100110000025ff80000106737472696e670c080006676f6f676c65"
            + "06737472696e670c07000576616c7565";

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    @Test
    void writesAndReadsWhatGoWrites() {
        byte[] value = "value".getBytes(StandardCharsets.UTF_8);
        assertEquals(TEXT, HexFormat.of().formatHex(Gob.encode("ID7")));
        assertEquals("ID7", Gob.decodeText(bytes(TEXT)));
        assertEquals(MAP, HexFormat.of().formatHex(Gob.encode(Map.of("google", value))));
        assertArrayEquals(value, Gob.decodeMap(bytes(MAP)).get("google"));
    }

    @Test
    void writesLongLengthsAsGoDoes() {
        byte[] map = Gob.encode(Map.of("google", "v".repeat(300).getBytes(StandardCharsets.UTF_8)));
        assertEquals("0d7f040102ff8000011001100000fe0150ff80000106737472696e670c080006676f6f676c6506737472696e670cfe013000fe012c7676",
                HexFormat.of().formatHex(map, 0, 55));
        assertEquals("fd0111760c00fd0111706969", HexFormat.of().formatHex(Gob.encode("i".repeat(70_000)), 0, 12));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 127, 128, 255, 256, 70_000})
    void readsWhatItWrites(int length) {
        byte[] value = new byte[length];
        Arrays.fill(value, (byte) 0xf5);
        Map<String, byte[]> read = Gob.decodeMap(Gob.encode(Map.of("github", value, "google", value)));
        assertArrayEquals(value, read.get("github"));
        assertArrayEquals(value, read.get("google"));
    }

    @Test
    void refusesWhatEndsEarlyOrIsOfAnotherType() {
        for (int end = 0; end < MAP.length(); end += 2) {
            byte[] cut = bytes(MAP.substring(0, end));
            assertThrows(IllegalArgumentException.class, () -> Gob.decodeMap(cut));
        }
        assertThrows(IllegalArgumentException.class, () -> Gob.decodeText(bytes(MAP)));
        assertThrows(IllegalArgumentException.class, () -> Gob.decodeMap(bytes(TEXT)));
        assertThrows(IllegalArgumentException.class, () -> Gob.decodeText(bytes("f8ffffffffffffffff")));
    }
}
