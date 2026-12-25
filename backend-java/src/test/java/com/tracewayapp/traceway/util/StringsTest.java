package com.tracewayapp.traceway.util;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class StringsTest {
    @Test
    void quotesLikePercentQ() {
        assertEquals("\"a\\\"b\\\\c\\n\\t\"", Quoting.quote("a\"b\\c\n\t"));
        assertEquals("\"\\x00\\x1f\\x7f\"", Quoting.quote("\0\u001f\u007f"));
        assertEquals("\"h\u00e9 \\u00a0\\u2028 \ud83d\ude00\"", Quoting.quote("h\u00e9 \u00a0\u2028 \ud83d\ude00"));
    }

    @Test
    void trimsAndSplitsUnicodeSpace() {
        assertEquals("a b", Strings.trimSpace("\u00a0\u3000 a b\t\n\u0085"));
        assertEquals(List.of("a", "b"), Strings.fields(" a\u2003b "));
        assertEquals("https://x", Strings.trimRight("https://x//", "/"));
    }

    @Test
    void parsesIntegersLikeAtoi() {
        assertEquals(-12, TextFormat.atoi("-12"));
        assertEquals(5, TextFormat.atoi("+5"));
        assertNull(TextFormat.atoi(""));
        assertNull(TextFormat.atoi(" 5"));
        assertNull(TextFormat.atoi("1_000"));
    }
}
