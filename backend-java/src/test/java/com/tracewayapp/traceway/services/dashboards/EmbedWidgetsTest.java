package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.dto.metrics.MetricQueryItem;
import com.tracewayapp.traceway.dto.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Widget;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbedWidgetsTest {
    private static final EmbedView VIEW = new EmbedView(Instant.EPOCH, Instant.EPOCH, Map.of("account", "one"));

    private static MetricQueryRequest query(String type, String sources) {
        return EmbedWidgets.query(new Widget("w_1", "", type, new RawJson("{\"sources\":" + sources + "}")), VIEW).orElseThrow();
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "line_chart; [{\"name\":\"a\",\"aggregation\":\"p95\"},{\"name\":\"b\"}]; false; p95,",
        "single_value; [{\"name\":\"a\",\"aggregation\":\"p95\"}]; true; p95",
        "gauge; [{\"name\":\"a\",\"aggregation\":\"avg\"}]; false; avg",
        "rating_bar; [{\"name\":\"a\",\"aggregation\":\"count\",\"groupBy\":\"rating\"}]; true; count",
        "breakdown_table; [{\"name\":\"a\",\"aggregation\":\"p75\",\"groupBy\":\"url.path\"},{\"name\":\"b\"}]; true; p75,count",
        "breakdown_table; [{\"name\":\"a\",\"aggregation\":\"sum\",\"groupBy\":\"url.path\"}]; true; sum"})
    void asksWhatTheDashboardPageAsks(String type, String sources, boolean wholeRange, String aggregations) {
        MetricQueryRequest request = query(type, sources);
        assertEquals(wholeRange, request.wholeRange());
        assertEquals(List.of(aggregations.split(",", -1)), request.queries().stream().map(MetricQueryItem::aggregation).toList());
        request.queries().forEach(q -> assertEquals("one", q.tagFilters().get("account")));
    }

    @Test
    void signedFiltersWinOverSavedOnes() {
        assertEquals(Map.of("account", "one", "state", "paid"),
                query("line_chart", "[{\"name\":\"a\",\"tagFilters\":{\"account\":\"two\",\"state\":\"paid\"}}]").queries()
                        .getFirst().tagFilters());
    }

    @Test
    void aQuerySourceKeepsOnlyTheSignedFilters() {
        MetricQueryItem source = query("line_chart", "[{\"type\":\"promql\",\"query\":\"sum(x)\",\"tagFilters\":{\"state\":\"paid\"}}]")
                .queries().getFirst();
        assertEquals("sum(x)", source.query());
        assertEquals(Map.of("account", "one"), source.tagFilters());
    }

    @Test
    void theViewerSeesOnlyWhatThePageDraws() {
        String config = "{\"unit\":\"ms\",\"thresholds\":[{\"value\":1,\"color\":\"red\"}],\"sources\":[{\"type\":\"metric\","
                + "\"name\":\"checkout.duration\",\"aggregation\":\"p95\",\"groupBy\":\"region\",\"label\":\"Checkout\","
                + "\"complement\":true,\"threshold\":250,\"tagFilters\":{\"account\":\"two\"}}]}";
        List<Widget> shown = EmbedWidgets.shown(List.of(new Widget("w_1", "Checkout", "line_chart", new RawJson(config)),
                new Widget("w_2", "Empty", "line_chart", new RawJson("{}"))));
        assertEquals("{\"sources\":[{\"type\":\"metric\",\"aggregation\":\"p95\",\"groupBy\":\"region\",\"label\":\"Checkout\","
                + "\"complement\":true}],\"thresholds\":[{\"value\":1,\"color\":\"red\"}],\"unit\":\"ms\"}",
                shown.getFirst().config().text());
        assertEquals("{}", shown.getLast().config().text());
        Widget unreadable = new Widget("w_3", "", "line_chart", new RawJson("{\"sources\":\"checkout.duration\"}"));
        assertThrows(IllegalStateException.class, () -> EmbedWidgets.shown(List.of(unreadable)));
    }

    @Test
    void theMetricNameIsNoFilter() {
        ApiException refusal = assertThrows(ApiException.class,
                () -> EmbedView.checked(null, null, Map.of("__name__", "secret"), List.of()));
        assertTrue(refusal.getMessage().contains("__name__"));
    }

    @ParameterizedTest
    @CsvSource({"30m,30", "last42h,2520", "7d,10080", "731d,1052640"})
    void relativeTimeframes(String timeframe, long minutes) {
        EmbedView view = EmbedView.checked(null, null, null, List.of(timeframe));
        assertEquals(Duration.ofMinutes(minutes), Duration.between(view.from(), view.to()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0m", "-1h", "week", "732d", "999999999999999999999d"})
    void otherTimeframesAreRefused(String timeframe) {
        assertThrows(ApiException.class, () -> EmbedView.checked(null, null, null, List.of(timeframe)));
    }

    @Test
    void oneRangeOnly() {
        Instant now = Instant.now();
        assertThrows(ApiException.class, () -> EmbedView.checked(now.minusSeconds(60), now, null, List.of("7d")));
        assertThrows(ApiException.class, () -> EmbedView.checked(null, null, null, List.of("1h", "2h")));
        assertThrows(ApiException.class, () -> EmbedView.checked(now.minusSeconds(60), null, null, List.of()));
        assertThrows(ApiException.class, () -> EmbedView.checked(now, now.minusSeconds(60), null, List.of()));
    }
}
