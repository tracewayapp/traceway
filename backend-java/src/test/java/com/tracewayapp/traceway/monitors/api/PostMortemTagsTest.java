package com.tracewayapp.traceway.monitors.api;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PostMortemTagsTest {
    @Test
    void normalizes() {
        assertEquals(List.of("redis", "cache", "abc"), PostMortemController.normalizeTags(List.of(" Redis ", "redis", "ca\"che", "", "a\\b,c")));
        assertEquals(List.of(), PostMortemController.normalizeTags(null));
    }

    @Test
    void refusesLongAndTooManyTags() {
        assertThrows(Refusal.class, () -> PostMortemController.normalizeTags(List.of("x".repeat(60))));
        assertThrows(Refusal.class, () -> PostMortemController.normalizeTags(IntStream.range(0, 21).mapToObj(i -> "tag" + i).toList()));
    }
}
