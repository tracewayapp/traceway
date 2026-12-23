package com.tracewayapp.traceway.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Expected values are what {@code path/filepath} gives. */
class GoPathTest {
    @ParameterizedTest
    @CsvSource({"'', .", "/, /", "///, /", "a.js, a.js", "dir/a.js, a.js", "dir/, dir", "/x/.., ..", "a\\b.js, a\\b.js"})
    void base(String path, String base) {
        assertEquals(base, GoPath.base(path));
    }

    @ParameterizedTest
    @CsvSource({"a.js, .js", "a.js.map, .map", "a, ''", "a., .", ".map, .map", "a.b/c, ''"})
    void extension(String path, String extension) {
        assertEquals(extension, GoPath.extension(path));
    }
}
