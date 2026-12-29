package com.tracewayapp.traceway.db.clickhouse;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InsertBlockTest {
    private static final InsertStatement INSERT = InsertStatement.of("t",
            "id, time, flags, value, body, service, attributes, plain", null);
    private static final Map<String, ColumnType> TYPES = TestTypes.of(Map.of("id", "UUID", "time", "DateTime64(9)", "flags", "UInt8",
            "value", "Float64", "body", "String", "service", "LowCardinality(String)",
            "attributes", "Map(LowCardinality(String), String)", "plain", "FixedString(3)"));

    private final Random random = new Random(1);
    private final InsertBlock.Joiner joiner = new InsertBlock.Joiner();

    private String text(int different) {
        int number = random.nextInt(different);
        return number == 0 ? "" : "\u20ac" + number + "-".repeat(number % 20);
    }

    private Object[] row(int different) {
        Map<String, String> attributes = new HashMap<>();
        for (int i = random.nextInt(4); i > 0; i--) {
            attributes.put(text(different), text(1000));
        }
        return new Object[] {new UUID(random.nextLong(), random.nextLong()), Instant.ofEpochSecond(random.nextInt(), 5),
            random.nextInt(256), random.nextDouble(), text(1000), text(different), attributes, "abc"};
    }

    private static InsertBlock encode(List<Object[]> rows) {
        return INSERT.encode(TYPES, rows, row -> row);
    }

    private void compare(int blocks, int different) {
        List<List<Object[]>> parts = new ArrayList<>();
        for (int i = 0; i < blocks; i++) {
            List<Object[]> part = new ArrayList<>();
            for (int j = random.nextInt(200); j >= 0; j--) {
                part.add(row(different));
            }
            parts.add(part);
        }
        compare(parts);
    }

    private void compare(List<List<Object[]>> parts) {
        ByteBuffer joined = joiner.join(INSERT, TYPES, parts.stream().map(InsertBlockTest::encode).toList());
        byte[] bytes = new byte[joined.remaining()];
        joined.get(bytes);
        assertArrayEquals(encode(parts.stream().flatMap(List::stream).toList()).bytes(), bytes);
    }

    /** With few and with many different texts, whose places take one, two or four bytes. */
    @Test
    void severalBlocksBecomeTheOneOfAllTheirRows() {
        assertTrue(InsertBlock.canJoin(INSERT, TYPES));
        for (int i = 0; i < 50; i++) {
            compare(1 + random.nextInt(10), 1 + random.nextInt(300));
        }
        compare(100, 100_000);
        compare(800, 1_000_000);
    }

    @Test
    void mapsMayAllBeEmpty() {
        Object[] empty = {new UUID(1, 2), Instant.EPOCH, 1, 1.0, "", "", null, ""};
        compare(List.of(List.<Object[]>of(empty), List.of(empty, empty)));
        compare(List.of(List.<Object[]>of(empty), List.<Object[]>of(row(5), row(5)), List.<Object[]>of(empty)));
    }

    @Test
    void listsAreNotJoined() {
        assertFalse(InsertBlock.canJoin(INSERT, TestTypes.of(Map.of("id", "UUID"))));
        assertFalse(InsertBlock.canJoin(InsertStatement.of("t", "ids", null), TestTypes.of(Map.of("ids", "Array(Int64)"))));
    }
}
