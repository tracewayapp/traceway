package com.tracewayapp.traceway.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class FloatTextTest {
    @ParameterizedTest
    @CsvSource({"12,12", "1_000,1000", "0x1p4,16", "0x_1p4,16", "0x1_0p4,256", "+5,5", ".5,0.5", "5.,5"})
    void parsesGoLiterals(String text, double expected) {
        assertEquals(expected, FloatText.tryParse(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " 5", "1__0", "_1", "1_", "1_e3", "1e400", "1e", "0x10", "+nan", "5d", "abc"})
    void refusesWhatGoRefuses(String text) {
        assertNull(FloatText.tryParse(text));
    }

    @Test
    void parsesSpecials() {
        assertEquals(Double.NEGATIVE_INFINITY, FloatText.tryParse("-inf"));
        assertEquals(Double.POSITIVE_INFINITY, FloatText.tryParse("infinity"));
    }

    @Test
    void shortestDigitsFollowTheWidth() {
        assertEquals("0.1", FloatText.f(0.1));
        assertEquals("0.10000000149011612", FloatText.f(0.1f));
        assertEquals("5e-324", FloatText.g(Double.MIN_VALUE));
    }
}
