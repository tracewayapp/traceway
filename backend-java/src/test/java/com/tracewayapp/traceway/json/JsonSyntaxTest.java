package com.tracewayapp.traceway.json;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The messages were taken from Go's encoding/json and time packages. */
class JsonSyntaxTest {
    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "~~|EOF",
        "{\"a\":|unexpected EOF",
        "x|invalid character 'x' looking for beginning of value",
        "{x|invalid character 'x' looking for beginning of object key string",
        "{\"a\" 1}|invalid character '1' after object key",
        "[1 2]|invalid character '2' after array element",
        "\"\\q\"|invalid escape sequence `\\q` in string",
        "\"\\ \"|invalid escape sequence \"\\\\ \" in string"})
    void wordsStreamErrorsAsGo(String text, String message) {
        assertEquals(Optional.of(message), JsonSyntax.streamError(bytes(text)));
    }

    @Test
    void aDocumentEndsWithItsValueAndAStreamDoesNot() {
        assertEquals(Optional.empty(), JsonSyntax.streamError(bytes("{} x")));
        assertEquals(Optional.of("invalid character 'x' after top-level value"), JsonSyntax.documentError(bytes("{} x")));
        assertEquals(Optional.of("unexpected end of JSON input"), JsonSyntax.documentError(bytes("{")));
        assertEquals(Optional.empty(), JsonSyntax.documentError(bytes(" {\"a\":[1,-2.5e3,\"\\u00e9\",null,true]} ")));
    }

    @Test
    void replacesWhatIsNotUnicodeOneByteAtATime() {
        byte[] sent = {'"', (byte) 0xe2, (byte) 0x82, '"'};
        assertArrayEquals(bytes("\"\uFFFD\uFFFD\""), JsonSyntax.replaceUnreadable(sent));
        assertArrayEquals(bytes("\"\uFFFDx\""), JsonSyntax.replaceUnreadable(bytes("\"\\ud800x\"")));
        byte[] fine = bytes("\"\\ud83d\\ude80 \\\\ud800\"");
        assertSame(fine, JsonSyntax.replaceUnreadable(fine));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "2024-01-15|parsing time \"2024-01-15\" as \"2006-01-02T15:04:05Z07:00\": cannot parse \"\" as \"T\"",
        "0x5|parsing time \"0x5\" as \"2006-01-02T15:04:05Z07:00\": cannot parse \"0x5\" as \"2006\"",
        "2024-01-15T10:30:00+25:00|parsing time \"2024-01-15T10:30:00+25:00\": time zone offset hour out of range"})
    void wordsTimeErrorsAsGo(String text, String message) {
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> GoJson.parseTime(text)).getMessage());
    }

    @Test
    void takesEveryOffsetGoTakes() {
        assertEquals(Instant.parse("2024-01-14T10:31:00Z"), GoJson.parseTime("2024-01-15T10:30:00+23:59").toInstant());
        assertEquals(Instant.parse("2024-01-15T16:00:00Z"), GoJson.parseTime("2024-01-15T10:30:00-05:30").toInstant());
        assertEquals(ZoneOffset.ofHours(2), GoJson.parseTime("2024-01-15T10:30:00+02:00").getOffset());
    }
}
