package com.tracewayapp.traceway.db.clickhouse;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LiteralsTest {
    private static String bind(String sql, Object... args) {
        return Literals.bind(sql, Arrays.asList(args));
    }

    @Test
    void writesEveryKindOfValueAsClickhouseGoDoes() {
        UUID id = UUID.fromString("5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b");
        assertEquals("a = 'x' AND b = 5 AND c = 1.5", bind("a = ? AND b = ? AND c = ?", "x", 5L, 1.5));
        assertEquals("'5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b'", bind("?", id));
        assertEquals("1 0 NULL", bind("? ? ?", true, false, null));
        assertEquals("id IN (['a', 'b'])", bind("id IN (?)", List.of("a", "b")));
    }

    @Test
    void escapesWhatWouldEndTheText() {
        assertEquals("'it\\'s \\\\ \\' OR 1=1 --'", bind("?", "it's \\ ' OR 1=1 --"));
        assertEquals("'a?b' 'c'", bind("? ?", "a?b", "c"), "a question mark in a value is no placeholder");
    }

    @Test
    void writesTimesInWholeSecondsOfUtc() {
        assertEquals("toDateTime('2026-03-01 19:00:01', 'UTC')", bind("?", Instant.parse("2026-03-01T19:00:01.999999999Z")));
    }

    @Test
    void keepsAnEscapedQuestionMark() {
        assertEquals("match(a, 'b?') AND c = 1", bind("match(a, 'b\\?') AND c = ?", 1));
    }

    @Test
    void refusesAMismatchOfPlaceholdersAndValues() {
        assertThrows(IllegalArgumentException.class, () -> bind("? ?", 1));
        assertThrows(IllegalArgumentException.class, () -> bind("?", 1, 2));
    }
}
