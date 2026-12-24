package com.tracewayapp.traceway.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class GoFloatTest {
    @ParameterizedTest
    @CsvSource({"12,12", "1_000,1000", "0x1p4,16", "0x_1p4,16", "0x1_0p4,256", "+5,5", ".5,0.5", "5.,5"})
    void parsesGoLiterals(String text, double expected) {
        assertEquals(expected, GoFloat.tryParse(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " 5", "1__0", "_1", "1_", "1_e3", "1e400", "1e", "0x10", "+nan", "5d", "abc"})
    void refusesWhatGoRefuses(String text) {
        assertNull(GoFloat.tryParse(text));
    }

    @Test
    void parsesSpecials() {
        assertEquals(Double.NEGATIVE_INFINITY, GoFloat.tryParse("-inf"));
        assertEquals(Double.POSITIVE_INFINITY, GoFloat.tryParse("infinity"));
    }

    @Test
    void shortestDigitsFollowTheWidth() {
        assertEquals("0.1", GoFloat.f(0.1));
        assertEquals("0.10000000149011612", GoFloat.f(0.1f));
        assertEquals("5e-324", GoFloat.g(Double.MIN_VALUE));
    }
}
