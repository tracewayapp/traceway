package com.tracewayapp.traceway.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Expected values are what {@code strconv} gives. */
class IntegerTextTest {
    @ParameterizedTest
    @CsvSource({"0, 10, 0", "-42, 10, -42", "+7, 10, 7", "09, 10, 9", "0x1F, 0, 31", "017, 0, 15", "0o17, 0, 15", "0b101, 0, 5",
            "1_000, 0, 1000", "ff, 16, 255", "9223372036854775807, 10, 9223372036854775807",
            "-9223372036854775808, 10, -9223372036854775808"})
    void parsesSigned(String text, int base, long value) throws Exception {
        assertEquals(value, IntegerText.parse(text, base));
    }

    @ParameterizedTest
    @CsvSource({"09, 0, invalid syntax", "'', 10, invalid syntax", "-, 10, invalid syntax", "1_000, 10, invalid syntax",
            "1__0, 0, invalid syntax", "0x, 0, invalid syntax", "9223372036854775808, 10, value out of range",
            "-9223372036854775809, 10, value out of range", "99999999999999999999, 10, value out of range"})
    void explainsWhatIsWrong(String text, int base, String problem) {
        assertEquals("strconv.ParseInt: parsing \"" + text + "\": " + problem,
                assertThrows(IntegerText.NumberException.class, () -> IntegerText.parse(text, base)).getMessage());
    }

    @Test
    void parsesUnsigned() throws Exception {
        assertEquals(-1, IntegerText.parseUnsigned("ffffffffffffffff", 16));
        assertEquals("strconv.ParseUint: parsing \"-1\": invalid syntax",
                assertThrows(IntegerText.NumberException.class, () -> IntegerText.parseUnsigned("-1", 10)).getMessage());
        assertThrows(IntegerText.NumberException.class, () -> IntegerText.parseUnsigned("10000000000000000", 16));
    }

    @ParameterizedTest
    @CsvSource({"99999999999999999999, 9223372036854775807", "-99999999999999999999, -9223372036854775808", "ten, 0"})
    void keepsTheNumberGoReturnsBesideTheError(String text, long nearest) {
        assertEquals(nearest, assertThrows(IntegerText.NumberException.class, () -> IntegerText.parse(text, 10)).nearest());
    }

    @Test
    void idsPast32BitsMatchNoRow() {
        assertEquals(42, TextFormat.atoi("+42"));
        assertEquals(Integer.MAX_VALUE, TextFormat.atoi("3000000000"));
        assertNull(TextFormat.atoi("9223372036854775808"));
        assertNull(TextFormat.atoi("\u0661"));
    }
}
