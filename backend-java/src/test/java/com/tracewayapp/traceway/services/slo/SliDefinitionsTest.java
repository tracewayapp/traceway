package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.slo.SliDefinition;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SliDefinitionsTest {
    private static SliDefinition check(String kind, String config) {
        return SliDefinitions.checked(kind, new RawJson(config), 5);
    }

    private static String problem(String kind, String config) {
        return assertThrows(ApiException.class, () -> check(kind, config)).getMessage();
    }

    @Test
    void metricNeedsAThreshold() {
        String metric = "{\"metricName\":\"cpu.used_pcnt\",\"aggregation\":\"avg\",\"operator\":\"lt\"%s}";
        assertEquals("Threshold is required.", problem("metric", metric.formatted("")));
        assertEquals("Threshold is required.", problem("metric", metric.formatted(",\"threshold\":null")));
        check("metric", metric.formatted(",\"threshold\":0"));
        check("metric", metric.formatted(",\"threshold\":90"));
    }

    @Test
    void spanAttributesMatchTheExplorer() {
        String span = "{\"attributes\":[{\"key\":\"%s\",\"value\":\"%s\"}],\"good\":\"availability\"}";
        assertEquals("An attribute filter needs a value.", problem("span", span.formatted("tenant", "")));
        assertEquals("Attribute keys cannot contain quotes or backslashes.", problem("span", span.formatted("te\\\"nant", "a")));
        check("span", span.formatted("tenant", "acme"));
    }

    @Test
    void monitorsAreCapped() {
        String ids = IntStream.rangeClosed(1, 51).mapToObj(String::valueOf).collect(Collectors.joining(","));
        assertEquals("At most 50 monitors are allowed.", problem("monitor", "{\"checkIds\":[" + ids + "]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"metricName\":\"browser.web_vital.lcp\",\"aggregation\":\"avg\",\"operator\":\"lte\",\"threshold\":2500}",
        "{\"metricName\":\"browser.page_view\",\"aggregation\":\"distribution\",\"operator\":\"lte\",\"threshold\":1}",
        "{\"metricName\":\"browser.web_vital.lcp\",\"aggregation\":\"distribution\",\"operator\":\"lte\",\"threshold\":2500,"
                + "\"missingIsBad\":true}",
        "{\"type\":\"promql\",\"query\":\"up\",\"operator\":\"lt\",\"threshold\":1,\"metricName\":\"x\"}",
        "{\"type\":\"promql\",\"query\":\"up\",\"operator\":\"lt\",\"threshold\":1,\"aggregation\":\"avg\"}",
        "{\"type\":\"promql\",\"query\":\"up\",\"operator\":\"lt\",\"threshold\":1,\"tags\":{\"region\":\"eu\"}}"})
    void metricsAreCountedAsTheyAreStored(String config) {
        problem("metric", config);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "promql|up[5m]", "promql|up @ end()", "promql|up offset -5m", "promql|rate(up[$unknown])", "logql|''",
        "logql|{service_name=\\\"api\\\"}",
        "traceql|{} | count_over_time()", "sql|up"})
    void queriesThatHaveNoNumberPerSliceAreRefused(String type, String query) {
        problem("metric", query(type, query));
    }

    @Test
    void aPromqlDefinitionIsStoredInOneForm() {
        SliDefinition saved = check("metric", query("promql", " max(avg_over_time(queue_depth[$__interval])) "));
        assertEquals(saved, check("metric", saved.config().text()));
    }

    @Test
    void aLogqlDefinitionIsStoredInOneForm() {
        SliDefinition saved = check("metric",
                query("logql", "sum(count_over_time({service_name=\\\"api\\\"}[$__auto])) or vector(0)"));
        assertEquals(saved, check("metric", saved.config().text()));
    }

    private static String query(String type, String query) {
        return "{\"type\":\"" + type + "\",\"query\":\"" + query + "\",\"operator\":\"lt\",\"threshold\":2}";
    }
}
