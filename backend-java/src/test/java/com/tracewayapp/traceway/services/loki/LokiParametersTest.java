package com.tracewayapp.traceway.services.loki;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.api.QueryForm;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LokiParametersTest {
    private static LokiParameters parameters(String query) {
        return new LokiParameters(QueryForm.of("", query));
    }

    private static String refusal(String query, Consumer<LokiParameters> read) {
        return assertThrows(QueryError.class, () -> read.accept(parameters(query))).getMessage();
    }

    @ParameterizedTest
    @CsvSource({
        "'',                           PT1H",
        "since=90m,                    PT1H30M",
        "start=1000&end=4000&since=5m, PT50M"})
    void theRange(String query, Duration length) {
        assertEquals(length, parameters(query).queryRange().length());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "since=-1m | invalid since: -1m",
        "start=4000&end=1000 | the end timestamp must not be before the start time",
        "since=722h | the query time range exceeds the limit (query length: 722h0m0s, limit: 721h0m0s)"})
    void refusesRanges(String query, String message) {
        assertEquals(message, refusal(query, LokiParameters::queryRange));
    }

    @Test
    void aStepIsWholeSeconds() {
        LokiParameters.Range hour = parameters("start=1000&end=4600").queryRange();
        assertEquals(Duration.ofSeconds(14), parameters("").step(hour));
        assertEquals(Duration.ofSeconds(1), parameters("").step(parameters("start=1000&end=1010").queryRange()));
    }

    @Test
    void theOrderAndTheNumberOfLines() {
        assertTrue(parameters("direction=FORWARD").isForward());
        assertEquals("invalid direction \"up\": must be forward or backward", refusal("direction=up", LokiParameters::isForward));
        assertEquals(100, parameters("").limit());
        assertEquals("limit must be a positive number", refusal("limit=0", LokiParameters::limit));
    }

    @Test
    void everySelectorParameterCounts() {
        assertEquals(2, parameters("match[]={a=\"1\"}&match={b=\"1\"}").lookup(UUID.randomUUID(), "match[]", "match")
                .selectors().size());
        assertEquals("17 selectors were sent; send at most 16", refusal("match={a=\"1\"}&".repeat(17),
                it -> it.lookup(UUID.randomUUID(), "match[]", "match")));
    }
}
