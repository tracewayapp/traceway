package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.error.ApiException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PostMortemTagsTest {
    @Test
    void normalizes() {
        assertEquals(List.of("redis", "cache", "abc"),
                PostMortemService.normalizeTags(List.of(" Redis ", "redis", "ca\"che", "", "a\\b,c")));
        assertEquals(List.of(), PostMortemService.normalizeTags(Arrays.asList(null, " ")));
    }

    @Test
    void refusesLongAndTooManyTags() {
        assertThrows(ApiException.class, () -> PostMortemService.normalizeTags(List.of("x".repeat(60))));
        List<String> tooMany = IntStream.range(0, 21).mapToObj(i -> "tag" + i).toList();
        assertThrows(ApiException.class, () -> PostMortemService.normalizeTags(tooMany));
    }
}
