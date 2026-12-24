package com.tracewayapp.traceway.db.clickhouse;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ColumnTypeTest {
    private static byte[] written(String type, Object value) {
        RowBinaryOutput out = new RowBinaryOutput();
        ColumnType.of(type).write(out, value);
        return out.toByteArray();
    }

    private static Object back(String type, Object value) throws IOException {
        return ColumnType.of(type).read(new RowBinaryInput(new ByteArrayInputStream(written(type, value))));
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
        assertArrayEquals("é".getBytes(StandardCharsets.UTF_8), (byte[]) back("LowCardinality(String)", "é"));
    }

    @Test
    void collectionsKeepTheirOrder() throws IOException {
        assertArrayEquals(new long[] {3, 1}, (long[]) back("Array(Int64)", new long[] {3, 1}));
        Map<String, String> tags = new TreeMap<>(Map.of("b", "2", "a", "1"));
        Object read = back("Map(LowCardinality(String), String)", tags);
        assertEquals(List.of("a", "b"), List.copyOf(((Map<?, ?>) read).keySet()));
        assertEquals(tags, read);
    }

    @Test
    void anAggregateStateIsNotReadable() {
        assertFalse(ColumnType.isSupported("AggregateFunction(max, Float64)"));
        assertTrue(ColumnType.isSupported("SimpleAggregateFunction(sum, UInt64)"));
        assertTrue(ColumnType.isSupported("Tuple(a Array(Int32), b Array(UInt64))"));
    }
}
