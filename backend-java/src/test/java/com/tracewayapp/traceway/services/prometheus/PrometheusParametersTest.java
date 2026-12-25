package com.tracewayapp.traceway.services.prometheus;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.query.promquery.MetricLookup;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PrometheusParametersTest {
    private static PrometheusParameters parameters(String query) {
        return new PrometheusParameters(QueryForm.of("", query));
    }

    private static String refusal(String query, Consumer<PrometheusParameters> read) {
        return assertThrows(QueryError.class, () -> read.accept(parameters(query))).getMessage();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "end=1 | invalid parameter \"start\": missing",
        "start=2&end=1&step=1 | end timestamp must not be before start time",
        "start=0&end=100000000&step=1h | the time range must be at most 731 days",
        "start=0&end=1&step=0 | zero or negative query resolution step widths are not accepted. Try a positive integer",
        "start=0&end=1&step=0.0001 | the query resolution step must be at least 1ms",
        "start=0&end=11001&step=1 | exceeded maximum resolution of 11000 points per timeseries. Try decreasing the query resolution (?step=XX)"})
    void refusesRanges(String query, String message) {
        assertEquals(message, refusal(query, PrometheusParameters::range));
    }

    @Test
    void aClientOnlyShortensTheTimeout() {
        assertEquals(Duration.ofSeconds(5), parameters("timeout=5s").timeout());
        assertEquals(Duration.ofSeconds(30), parameters("timeout=5m").timeout());
        assertEquals("invalid parameter \"timeout\": must be positive", refusal("timeout=0", PrometheusParameters::timeout));
    }

    @Test
    void labelsSinceTheEpochAreReadFromTheLongestRange() {
        MetricLookup lookup = parameters("start=0").lookup(UUID.randomUUID());
        assertEquals(Duration.ofDays(731), Duration.between(lookup.start(), lookup.end()));
        assertEquals("no match[] parameter provided", refusal("", it -> it.lookupWithSelector(UUID.randomUUID())));
    }
}
