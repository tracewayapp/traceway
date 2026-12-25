package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.Json;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EmbedLinkRequestTest {
    private static EmbedLinkRequest read(String json) {
        return Json.decode(json.getBytes(StandardCharsets.UTF_8), EmbedLinkRequest.class);
    }

    @Test
    void readsTheOptions() {
        assertEquals(EmbedLinkRequest.NONE, read("{}"));
        assertEquals(7L, read("{\"expiresInDays\":7}").expiresInDays());
        assertEquals(Instant.EPOCH, read("{\"from\":\"1970-01-01T00:00:00Z\"}").from());
        assertEquals(EmbedLinkRequest.NONE, read("{\"from\":\"0001-01-01T00:00:00Z\"}"));
    }

    /** A misspelled option would otherwise make a link that shows more than its host meant. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"extra\":true}", "{\"tagFilter\":{\"account\":\"one\"}}", "{\"expiresInDays\":\"7\"}"})
    void refusesWhatItDoesNotKnow(String json) {
        assertThrows(JacksonException.class, () -> read(json));
    }
}
