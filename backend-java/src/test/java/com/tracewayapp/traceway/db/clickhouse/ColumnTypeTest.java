package com.tracewayapp.traceway.db.clickhouse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ColumnTypeTest {
    private static final long DICTIONARY = 1 << 9 | 1 << 10;

    private static byte[] written(String type, Object... values) {
        NativeOutput out = new NativeOutput();
        ColumnType.of(type).writePrefix(out);
        ColumnType.of(type).write(out, values);
        return out.toByteArray();
    }

    /** A column of one value that is no list looks the same in both formats. */
    private static Object back(String type, Object value) throws IOException {
        return read(type, written(type, value));
    }

    private static Object read(String type, byte[] rowBinary) throws IOException {
        return ColumnType.of(type).read(new RowBinaryInput(new ByteArrayInputStream(rowBinary)));
    }

    /** What a column is made of, as hex: a {@code Long} or {@code Double} takes 8 bytes, a text its length and itself. */
    private static String hex(Object... parts) {
        StringBuilder text = new StringBuilder();
        for (Object part : parts) {
            text.append(switch (part) {
                case Long number -> hex(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(number));
                case Double number -> hex(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(number));
                case byte[] bytes -> HexFormat.of().formatHex(bytes);
                default -> hex(new byte[] {(byte) utf8(part).length}, utf8(part));
            });
        }
        return text.toString();
    }

    private static String hex(ByteBuffer bytes) {
        return HexFormat.of().formatHex(bytes.array());
    }

    private static byte[] utf8(Object text) {
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void assertWritten(String expected, String type, Object... values) {
        assertEquals(expected, HexFormat.of().formatHex(written(type, values)));
    }

    @Test
    void numbersKeepTheirRange() throws IOException {
        assertEquals(200L, back("UInt8", 200L));
        assertEquals(-5L, back("Int8", -5L));
        assertEquals(Long.MIN_VALUE, back("Int64", Long.MIN_VALUE));
        assertEquals(new BigInteger("18446744073709551615"), back("UInt64", -1L));
        assertEquals(0.1, back("Float64", 0.1));
        assertEquals((double) 0.1f, back("Float32", 0.1));
    }

    @Test
    void timesAreCutToWhatTheColumnKeeps() throws IOException {
        Instant time = Instant.parse("2026-03-01T19:00:01.123456789Z");
        assertEquals(time, back("DateTime64(9, 'UTC')", time));
        assertEquals(Instant.parse("2026-03-01T19:00:01.123Z"), back("DateTime64(3)", time));
        assertEquals(Instant.parse("2026-03-01T19:00:01Z"), back("DateTime", time));
        Instant early = Instant.parse("1969-12-31T23:59:59.5Z");
        assertEquals(early, back("DateTime64(6, 'UTC')", early));
    }

    @Test
    void missingTextIsEmptyAndANullableValueIsNull() throws IOException {
        assertArrayEquals(new byte[0], (byte[]) back("String", null));
        assertNull(back("Nullable(UUID)", null));
        UUID id = UUID.fromString("5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b");
        assertEquals(id, back("Nullable(UUID)", id));
        assertWritten(hex(new byte[] {1, 0, 0}, 0L, 0L, id.getMostSignificantBits(), id.getLeastSignificantBits(), 0L, 0L),
                "Nullable(UUID)", null, id, new UUID(0, 0));
        assertWritten("01000000", "Nullable(String)", null, "");
    }

    @Test
    void differentTextsAreSentOnce() {
        assertWritten(hex(1L, DICTIONARY, 3L, "a", "", "é", 5L, new byte[] {0, 1, 0, 2, 1}),
                "LowCardinality(String)", "a", "", "a", "é", null);
        byte[] many = written("LowCardinality(String)", IntStream.range(0, 300).mapToObj(String::valueOf).toArray());
        assertEquals(hex(1L, DICTIONARY | 1, 300L), hex((Object) Arrays.copyOf(many, 24)));
        assertEquals(hex((Object) new byte[] {43, 1}), hex((Object) Arrays.copyOfRange(many, many.length - 2, many.length)));
    }

    @Test
    void collectionsKeepTheirOrder() throws IOException {
        assertWritten(hex(2L, 2L, 3L, 3L, 1L, 5L), "Array(Int64)", new long[] {3, 1}, new long[0], new long[] {5});
        assertWritten(hex(1L, 1L, 2L, DICTIONARY, 1L, "f", 2L, new byte[2]),
                "Array(LowCardinality(String))", List.of("f"), List.of("f"));
        assertWritten(hex(1L, 2L, new byte[] {3, 0, 0, 0, 4, 0, 0, 0}, 1L, 2L, 0.5, 1.0), "Tuple(Array(Int32), Array(Float64))",
                List.of(List.of(3), new double[] {0.5}), List.of(List.of(4), new double[] {1}));
        byte[] map = HexFormat.of().parseHex(hex(new byte[] {2}, "a", "1", "b", "2"));
        Object read = read("Map(LowCardinality(String), String)", map);
        assertEquals(List.of("a", "b"), List.copyOf(((Map<?, ?>) read).keySet()));
        assertEquals(Map.of("a", "1", "b", "2"), read);
    }

    @Test
    void mapsAreWrittenByKey() {
        Map<String, String> tags = new TreeMap<>(Map.of("b", "2", "a", "1")).descendingMap();
        assertWritten(hex(1L, 2L, 2L, 3L, DICTIONARY, 2L, "a", "b", 3L, new byte[] {0, 1, 0}, "1", "2", "3"),
                "Map(LowCardinality(String), String)", tags, null, Map.of("a", "3"));
        assertArrayEquals(written("Map(LowCardinality(String), String)", tags, new TreeMap<>(tags), null, tags),
                written("Map(LowCardinality(String), String)", tags, tags, null, tags));
        assertWritten(hex(1L, 0L), "Map(LowCardinality(String), String)", Map.of());
    }

    @Test
    void anAggregateStateIsNotReadable() {
        assertFalse(ColumnType.isSupported("AggregateFunction(max, Float64)"));
        assertTrue(ColumnType.isSupported("SimpleAggregateFunction(sum, UInt64)"));
        assertTrue(ColumnType.isSupported("Tuple(a Array(Int32), b Array(UInt64))"));
    }
}
