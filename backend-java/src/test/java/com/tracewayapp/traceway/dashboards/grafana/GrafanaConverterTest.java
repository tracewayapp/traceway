package com.tracewayapp.traceway.dashboards.grafana;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.grafana.GrafanaConverter.Converted;
import com.tracewayapp.traceway.json.RawJson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class GrafanaConverterTest {
    private static JsonNode config(Converted converted, int widget) {
        return RawJson.treeOrNull(converted.widgets().get(widget).config());
    }

    private static JsonNode source(Converted converted, int widget) {
        return config(converted, widget).get("sources").get(0);
    }

    private static void assertWarned(Converted converted, String text) {
        assertTrue(converted.warnings().stream().anyMatch(w -> w.contains(text)), text + " in " + converted.warnings());
    }

    @Test
    void convertsPanelsWithTheirQueriesAndLayout() throws IOException {
        Converted converted = GrafanaConverter.convert(new RawJson("""
                {"title": "Node Overview", "description": "Host health", "panels": [
                  {"type": "row", "title": "Network", "panels": [
                    {"type": "timeseries", "title": "Receive Throughput", "gridPos": {"h": 8, "w": 12},
                     "fieldConfig": {"defaults": {"unit": "bytes"}},
                     "targets": [{"expr": "sum by (instance) (rate(node_network_receive_bytes_total{device!=\\"lo\\",job=\\"node\\"}[5m]))",
                       "datasource": {"type": "prometheus"}}]}]},
                  {"type": "timeseries", "title": "Requests",
                   "targets": [{"expr": "sum by (instance) (rate(http_requests_total{instance=~\\"$instance\\",job=\\"api\\"}[$__rate_interval]))"}]},
                  {"type": "stat", "title": "Load 1m", "gridPos": {"h": 4, "w": 6},
                   "targets": [{"expr": "node_load1{instance=\\"web-1\\"}"}]},
                  {"type": "gauge", "title": "Memory Available", "gridPos": {"h": 8, "w": 18},
                   "fieldConfig": {"defaults": {"unit": "percent"}},
                   "targets": [{"expr": "avg(node_memory_MemAvailable_percent)"}, {"expr": "node_hidden_metric", "hide": true}]},
                  {"type": "text", "title": "Notes"}]}"""));
        assertEquals("Node Overview", converted.name());
        assertEquals("Host health", converted.description());
        assertEquals(List.of("line_chart", "line_chart", "single_value", "gauge"),
                converted.widgets().stream().map(w -> w.widgetType()).toList());
        assertEquals(4, converted.widgets().stream().map(w -> w.id()).filter(id -> !id.isEmpty()).distinct().count());

        assertEquals("promql", source(converted, 0).get("type").textValue());
        assertEquals("sum by (instance) (rate(node_network_receive_bytes_total{device!=\"lo\",job=\"node\"}[5m]))",
                source(converted, 0).get("query").textValue());
        assertLayout(config(converted, 0), "By", 2, "md");
        assertEquals("sum by (instance) (rate(http_requests_total{job=\"api\"}[$__rate_interval]))",
                source(converted, 1).get("query").textValue());
        assertLayout(config(converted, 2), "", 1, "sm");
        assertEquals(1, config(converted, 3).get("sources").size());
        assertEquals("avg(node_memory_MemAvailable_percent)", source(converted, 3).get("query").textValue());
        assertLayout(config(converted, 3), "%", 3, "md");
        assertWarned(converted, "Dropped instance=~\"$instance\"");
        assertWarned(converted, "unsupported panel type");
    }

    private static void assertLayout(JsonNode config, String unit, int columns, String size) {
        assertEquals(unit, config.path("unit").asText(""));
        assertEquals(columns, config.path("colSpan").asInt());
        assertEquals(size, config.path("size").asText());
    }

    private static Converted single(String type, String expression) throws IOException {
        return GrafanaConverter.convert(RawJson.of(Map.of("title", "One", "panels", List.of(Map.of("type", type,
                "title", "Panel", "targets", List.of(Map.of("expr", expression)))))));
    }

    @Test
    void aVariableOutsideAMatcherFallsBackToTheMetric() throws IOException {
        Converted converted = single("timeseries",
                "sum by (instance) (rate(http_requests_total{job=\"api\", instance=~\"$instance\"}[$interval]))");
        JsonNode source = source(converted, 0);
        assertEquals("metric", source.get("type").textValue());
        assertEquals("http_requests_total", source.get("name").textValue());
        assertEquals("sum", source.get("aggregation").textValue());
        assertEquals("instance", source.get("groupBy").textValue());
        assertEquals("{\"job\":\"api\"}", source.get("tagFilters").toString());
        List.of("is not a variable", "rate", "only exact matches").forEach(text -> assertWarned(converted, text));
    }

    @Test
    void aRangeVectorFallsBackToTheMetric() throws IOException {
        Converted converted = single("table", "up{job=\"api\"}[5m]");
        assertEquals("metric", source(converted, 0).get("type").textValue());
        assertEquals("up", source(converted, 0).get("name").textValue());
        assertWarned(converted, "range vector");
    }

    @Test
    void readsAnApiResponse() throws IOException {
        Converted converted = GrafanaConverter.convert(new RawJson("{\"dashboard\":{\"title\":\"Wrapped\",\"panels\":[{\"type\":"
                + "\"timeseries\",\"title\":\"CPU\",\"targets\":[{\"expr\":\"node_cpu_seconds_total\"}]}]}}"));
        assertEquals("Wrapped", converted.name());
        assertEquals(1, converted.widgets().size());
    }

    @Test
    void keepsTheLegendsAndDataSourcesOfNewerExports() throws IOException {
        Converted converted = GrafanaConverter.convert(new RawJson("""
                {"title": "Newer", "panels": [
                 {"type": "timeseries", "title": "Auto legend", "targets": [{"expr": "up", "legendFormat": "__auto"}]},
                 {"type": "timeseries", "title": "Loki panel", "datasource": {"type": "loki", "uid": "l"},
                  "targets": [{"expr": "rate({job=\\"x\\"}[5m])"}]},
                 {"type": "timeseries", "title": "Elastic panel", "datasource": {"type": "elasticsearch", "uid": "e"},
                  "targets": [{"expr": "status:500"}]},
                 {"type": "timeseries", "title": "Old variables", "targets": [{"expr": "up{instance=~\\"[[instance]]\\"}"}]}]}"""));
        assertEquals(List.of("Auto legend", "Loki panel", "Old variables"), converted.widgets().stream().map(Widget::title).toList());
        assertEquals("promql", source(converted, 0).get("type").textValue());
        assertTrue(!converted.widgets().get(0).config().text().contains("__auto"), "Grafana's default legend is not a label");
        assertEquals("logql", source(converted, 1).get("type").textValue());
        assertEquals("rate({job=\"x\"}[5m])", source(converted, 1).get("query").textValue());
        assertWarned(converted, "only Prometheus, Loki and Tempo queries");
        assertWarned(converted, "Dropped instance=~\"[[instance]]\"");
    }

    @Test
    void bindsVariablesToTheirSavedSelections() throws IOException {
        Converted converted = GrafanaConverter.convert(new RawJson("""
                {"__inputs":[{"name":"DS_LOGS","type":"datasource","pluginId":"loki"}],
                 "templating":{"list":[{"type":"query","name":"service","current":{"value":"api.prod"}},
                 {"name":"env","current":{"value":["prod","canary"]}},{"name":"metrics","type":"datasource","query":"prometheus"}]},
                 "panels":[{"type":"timeseries","datasource":{"type":"mixed"},"targets":[
                 {"datasource":"${DS_LOGS}","expr":"sum(count_over_time({service_name=~\\"$service\\",env=~\\"${env:regex}\\"}[$__auto]))"},
                 {"datasource":{"uid":"$metrics"},"expr":"sum(queue_depth{server_name=\\"[[service]]\\"})"},
                 {"datasource":"Loki","expr":"sum(rate({service_name=\\"api\\",region=~\\"$unavailable\\"}[1m]))"},
                 {"datasource":"Loki","expr":"{service_name=\\"api\\"}"}]}]}"""));
        List<String> sources = new ArrayList<>();
        config(converted, 0).get("sources").forEach(s -> sources.add(s.get("type").textValue() + " " + s.get("query").textValue()));
        assertEquals(List.of(
                "logql sum(count_over_time({service_name=~\"api\\\\.prod\", env=~\"prod|canary\"}[$__auto]))",
                "promql sum(queue_depth{server_name=\"api.prod\"})",
                "logql sum(rate({service_name=\"api\"}[1m]))"), sources);
        List.of("saved selection", "Dropped region", "Skipped a Loki query").forEach(text -> assertWarned(converted, text));
    }

    @Test
    void refusesWhatIsNotJson() {
        assertThrows(IOException.class, () -> GrafanaConverter.convert(new RawJson("not json")));
    }

    static Stream<Arguments> matchers() {
        return Stream.of(
                Arguments.of("up{window=\"$__interval\", instance=\"$instance\"}", "up{window=\"$__interval\"}",
                        List.of("instance=\"$instance\"")),
                Arguments.of("up{window=\"${__rate_interval_ms}\",instance=\"${instance}\"}", "up{window=\"${__rate_interval_ms}\"}",
                        List.of("instance=\"${instance}\"")),
                Arguments.of("up{job=\"foo,}\",instance=\"$instance\"}", "up{job=\"foo,}\"}", List.of("instance=\"$instance\"")),
                Arguments.of("up{instance=\"$instance\", job=\"a,b\"}", "up{job=\"a,b\"}", List.of("instance=\"$instance\"")),
                Arguments.of("rate(x{job=\"api\"}[${__interval}])", "rate(x{job=\"api\"}[${__interval}])", List.of()),
                Arguments.of("label_replace(up{a=\"$a\"}, \"d\", \"{$1}\", \"s\", \"(.*)\")",
                        "label_replace(up{}, \"d\", \"{$1}\", \"s\", \"(.*)\")", List.of("a=\"$a\"")));
    }

    @ParameterizedTest
    @MethodSource("matchers")
    void dropsMatchersOnVariables(String query, String expected, List<String> dropped) {
        Variables.Rewritten rewritten = Variables.NONE.rewriteMatchers(query);
        assertEquals(expected, rewritten.query());
        assertEquals(dropped, rewritten.dropped());
    }
}
