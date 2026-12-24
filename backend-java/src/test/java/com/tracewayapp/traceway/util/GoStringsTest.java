package com.tracewayapp.traceway.util;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class GoStringsTest {
    @Test
    void quotesLikePercentQ() {
        assertEquals("\"a\\\"b\\\\c\\n\\t\"", GoQuote.quote("a\"b\\c\n\t"));
        assertEquals("\"\\x00\\x1f\\x7f\"", GoQuote.quote("\0\u001f\u007f"));
        assertEquals("\"h\u00e9 \\u00a0\\u2028 \ud83d\ude00\"", GoQuote.quote("h\u00e9 \u00a0\u2028 \ud83d\ude00"));
    }

    @Test
    void trimsAndSplitsUnicodeSpace() {
        assertEquals("a b", GoStrings.trimSpace("\u00a0\u3000 a b\t\n\u0085"));
        assertEquals(List.of("a", "b"), GoStrings.fields(" a\u2003b "));
        assertEquals("https://x", GoStrings.trimRight("https://x//", "/"));
    }

    @Test
    void parsesIntegersLikeAtoi() {
        assertEquals(-12, GoFormat.atoi("-12"));
        assertEquals(5, GoFormat.atoi("+5"));
        assertNull(GoFormat.atoi(""));
        assertNull(GoFormat.atoi(" 5"));
        assertNull(GoFormat.atoi("1_000"));
    }
}
