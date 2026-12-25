package com.tracewayapp.traceway.db;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RecordMapperTest {
    record Item(UUID id, String displayName, int uses, Integer limit, boolean enabled, Instant createdAt, List<String> tags) {}

    record Partial(String name, @Nullable String note) {}

    record Picky(int value) {
        Picky {
            if (value < 0) {
                throw new IllegalArgumentException("negative");
            }
        }
    }

    private final Database database = TestDatabases.sqlite();

    @AfterEach
    void close() throws Exception {
        database.close();
    }

    private <T> T one(Class<T> type, String sql) {
        return database.jdbc().sql(sql).query(type).single();
    }

    @Test
    void columnsMatchByNameInAnyOrder() {
        Item item = one(Item.class, "SELECT '[\"a\"]' AS tags, '2026-01-02 03:04:05.5 +0000 UTC' AS created_at, 1 AS enabled,"
                + " NULL AS \"limit\", 7 AS uses, 'Name' AS display_name, '5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b' AS id");

        assertEquals(new Item(UUID.fromString("5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b"), "Name", 7, null, true,
                Instant.parse("2026-01-02T03:04:05.5Z"), List.of("a")), item);
    }

    @Test
    void nullIsZeroForAPrimitive() {
        assertEquals(new Picky(0), one(Picky.class, "SELECT NULL AS value"));
    }

    @Test
    void theColumnsOfEachQueryDecide() {
        assertEquals(new Partial("a", "b"), one(Partial.class, "SELECT 'a' AS name, 'b' AS note"));
        assertEquals(new Partial("a", "b"), one(Partial.class, "SELECT 'b' AS note, 'a' AS name"));
        assertEquals(new Partial("a", null), one(Partial.class, "SELECT 'a' AS name"));
        assertThrows(IllegalArgumentException.class, () -> one(Partial.class, "SELECT 'b' AS note"));
    }

    @Test
    void whatTheConstructorThrowsIsNotWrapped() {
        assertEquals("negative", assertThrows(IllegalArgumentException.class,
                () -> one(Picky.class, "SELECT -1 AS value")).getMessage());
    }

    @Test
    void aStreamThatWouldKeepTheConnectionIsRefused() {
        var names = database.jdbc().sql("SELECT 'a' AS name").query(Partial.class);

        assertThrows(UnsupportedOperationException.class, names::stream);
        assertEquals(List.of(new Partial("a", null)), names.list());
    }
}
