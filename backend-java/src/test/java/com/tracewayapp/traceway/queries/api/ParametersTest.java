package com.tracewayapp.traceway.queries.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tracewayapp.traceway.queries.QueryError;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ParametersTest {
    private static final Instant HALF_PAST = Instant.parse("2026-03-01T10:00:00.5Z");

    private static void assertRefused(String message, Executable read) {
        assertEquals(message, assertThrows(QueryError.class, read).getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1772359200.5", "1772359200.4996", "2026-03-01T10:00:00.5Z", "2026-03-01T11:00:00.5+01:00", "1.7723592005e9"})
    void prometheusTimes(String value) {
        assertEquals(HALF_PAST, Parameters.prometheusTime(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "x", "NaN", "Inf", "2026-13-01T00:00:00Z", "2026-03-01"})
    void refusedPrometheusTimes(String value) {
        assertRefused("cannot parse \"" + value + "\" to a valid timestamp", () -> Parameters.prometheusTime(value));
    }

    /** As in Go, where such a number of seconds overflows. */
    @Test
    void aTimeTooFarAheadIsFarInThePast() {
        assertEquals(Parameters.prometheusTime("-1e300"), Parameters.prometheusTime("1e300"));
    }

    @ParameterizedTest
    @CsvSource({"15, PT15S", "0.25, PT0.25S", "1h30m, PT1H30M", "1d, PT24H", "-3, PT-3S", "0, PT0S"})
    void durations(String value, Duration expected) {
        assertEquals(expected, Parameters.duration(value));
    }

    @Test
    void refusedDurations() {
        assertRefused("cannot parse \"x\" to a valid duration", () -> Parameters.duration("x"));
        assertRefused("cannot parse \"1e30\" to a valid duration: it overflows int64", () -> Parameters.duration("1e30"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1772359200500000000", "1772359200.5", "2026-03-01T10:00:00.5Z"})
    void lokiTimes(String value) {
        assertEquals(HALF_PAST, Parameters.lokiTime(value));
    }

    @Test
    void lokiTimesKeepNanoseconds() {
        assertEquals(1, Parameters.lokiTime("1772359200.000000001").getNano());
        assertEquals(HALF_PAST.minusMillis(500), Parameters.lokiTime("1772359200"));
    }

    @Test
    void refusedLokiTimes() {
        assertRefused("timestamp \"3000-01-01T00:00:00Z\" outside nanosecond range", () -> Parameters.lokiTime("3000-01-01T00:00:00Z"));
        assertRefused("invalid fractional seconds \"1.x\"", () -> Parameters.lokiTime("1.x"));
        assertRefused("cannot parse \"x\" to a valid timestamp", () -> Parameters.lokiTime("x"));
    }
}
