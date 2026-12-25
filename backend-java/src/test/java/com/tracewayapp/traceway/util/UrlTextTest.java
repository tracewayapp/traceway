package com.tracewayapp.traceway.util;

import com.tracewayapp.traceway.net.Headers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UrlTextTest {
    @Test
    void goUrlHelpers() throws Exception {
        assertEquals("/a/b", UrlText.cleanPath("/a//b/./c/.."));
        assertEquals("/", UrlText.cleanPath("/"));
        assertEquals("a b+", UrlText.pathUnescape("a%20b+"));
        assertThrows(UrlText.EscapeException.class, () -> UrlText.pathUnescape("%zz"));
        assertEquals(Map.of("a", List.of("1", "2"), "b c", List.of("")), UrlText.parseQuery("a=1&a=2&b+c"));
        assertEquals("+x%2Fy%2A~-_.%C3%A9%25", UrlText.queryEscape(" x/y*~-_.é%"));
        assertEquals("Content-Type", Headers.canonical("content-type"));
        assertEquals("X-Forwarded-For", Headers.canonical("x-FORWARDED-for"));
    }
}
