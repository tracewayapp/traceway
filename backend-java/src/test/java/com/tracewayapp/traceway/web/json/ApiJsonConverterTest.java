package com.tracewayapp.traceway.web.json;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiJsonConverterTest {
    record Named(String name) {}

    @Test
    void whatIsNotUtf8IsReplaced() {
        assertEquals(new Named("a\uFFFDb"), ApiJsonConverter.parse("{\"name\":\"a\u00FFb\"}".getBytes(ISO_8859_1), Named.class));
        assertEquals(new Named("日本 é"), ApiJsonConverter.parse("{\"name\":\"日本 é\"}".getBytes(UTF_8), Named.class));
    }

    record Kept(String name, RawJson config) {}

    /** Jackson reads texts of more than 32,768 characters in another way. */
    @ParameterizedTest
    @ValueSource(ints = {10, 40_000, 3_000_000})
    void aRawPartOfAnyLengthIsKept(int length) {
        String config = "{\"b\":1.50,\"a\":\"" + "é".repeat(length) + "\"}";
        String body = "{\"name\":\"日本 😀\",\"config\": " + config + " }";
        assertEquals(new Kept("日本 😀", new RawJson(config)), ApiJsonConverter.parse(body.getBytes(UTF_8), Kept.class));
        assertEquals(new Kept("日本 😀", new RawJson(config)), Json.decode(body, Kept.class));
    }

    @Test
    void nullIsAnObjectWithoutFields() {
        assertEquals(new Named(""), ApiJsonConverter.parse("null".getBytes(UTF_8), Named.class));
    }
}
