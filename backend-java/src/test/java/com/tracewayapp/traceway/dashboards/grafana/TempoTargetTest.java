package com.tracewayapp.traceway.dashboards.grafana;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.dashboards.grafana.GrafanaConverter.Converted;
import com.tracewayapp.traceway.dashboards.grafana.GrafanaConverter.SkippedException;
import com.tracewayapp.traceway.dashboards.grafana.Variables.Selection;
import com.tracewayapp.traceway.json.RawJson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TempoTargetTest {
    /** The type and query of each source of the first widget. */
    private static List<List<String>> sources(Converted converted) {
        List<List<String>> sources = new ArrayList<>();
        for (JsonNode source : RawJson.treeOrNull(converted.widgets().getFirst().config()).get("sources")) {
            sources.add(List.of(source.get("type").textValue(), source.get("query").textValue()));
        }
        return sources;
    }

    private static void assertWarned(Converted converted, String text) {
        assertTrue(converted.warnings().stream().anyMatch(w -> w.contains(text)), text + " in " + converted.warnings());
    }

    @Test
    void metricsQueriesBecomeWidgets() throws IOException {
        Converted converted = GrafanaConverter.convert(new RawJson("""
                {"title": "Traces",
                    "templating": {"list": [{"name": "service", "type": "query", "current": {"value": "checkout"}}, {"name": "route", "type": "query", "current": {"value": "$__all"}}]},
                    "panels": [
                    {"type": "timeseries", "title": "Error rate", "datasource": {"type": "tempo", "uid": "t"},
                      "targets": [{"queryType": "traceql", "query": "{ resource.service.name = \\"$service\\" && status = error } | rate()", "legendFormat": "errors"}]},
                    {"type": "table", "title": "Slow traces", "datasource": {"type": "tempo", "uid": "t"},
                      "targets": [{"queryType": "traceql", "query": "{ duration > 1s }"}]},
                    {"type": "timeseries", "title": "Builder", "datasource": {"type": "tempo", "uid": "t"},
                      "targets": [{"queryType": "traceqlSearch", "query": "{}"}]},
                    {"type": "timeseries", "title": "By route", "datasource": {"type": "tempo", "uid": "t"},
                      "targets": [{"queryType": "traceql", "query": "{ span.http.route =~ \\"$route\\" } | rate()"}]}
                  ]}"""));
        assertEquals(List.of("Error rate"), converted.widgets().stream().map(w -> w.title()).toList());
        assertEquals(List.of(List.of("traceql", "{ resource.service.name = \"checkout\" && status = error } | rate()")),
                sources(converted));
        assertTrue(converted.widgets().getFirst().config().text().contains("\"label\":\"errors\""));
        for (String warning : List.of("Fixed $service", "searches traces", "written as text", "without a saved selection")) {
            assertWarned(converted, warning);
        }
        assertFalse(converted.warnings().stream().anyMatch(w -> w.contains("only Prometheus")), converted.warnings()::toString);
    }

    @Test
    void aMixedPanelKeepsEveryLanguage() throws IOException {
        Converted converted = GrafanaConverter.convert(new RawJson("""
                {
                    "__inputs":[{"name":"DS_TRACES","type":"datasource","pluginId":"tempo"}],
                    "templating":{"list":[
                      {"name":"env","current":{"value":["prod.east","canary"]}},
                      {"name":"service","current":{"value":"api"}},
                      {"name":"traces","type":"datasource","query":"tempo"}
                    ]},
                    "panels":[{"type":"timeseries","datasource":{"type":"mixed"},"targets":[
                      {"datasource":{"type":"custom"},"query":{"mode":"sql"},"queryType":3},
                      {"datasource":"Prometheus","expr":"up{job=\\"$service\\"}"},
                      {"datasource":"Loki","expr":"sum(rate({service_name=\\"$service\\"}[1m]))"},
                      {"datasource":"${DS_TRACES}","query":"{ span.env =~ \\"${env:regex}\\" } | rate()"},
                      {"datasource":{"uid":"$traces"},"query":"{ name != \\"[[service]]\\" } | count_over_time()"},
                      {"datasource":"Tempo","query":"{ name = \\"prefix-$service\\" } | rate()"},
                      {"datasource":"Tempo","query":{"mode":"builder"}}
                    ]}]}"""));
        assertEquals(1, converted.widgets().size());
        assertEquals(List.of(List.of("promql", "up{job=\"api\"}"),
                List.of("logql", "sum(rate({service_name=\"api\"}[1m]))"),
                List.of("traceql", "{ span.env =~ \"prod\\\\.east|canary\" } | rate()"),
                List.of("traceql", "{ name != \"api\" } | count_over_time()")), sources(converted));
        assertWarned(converted, "embedded variable");
        assertWarned(converted, "only TraceQL queries written as text");
    }

    @Test
    void modesAreCheckedAndATargetWithoutADataSourceIsReadByItsType() throws IOException {
        Converted converted = GrafanaConverter.convert(new RawJson("""
                {"panels":[{"type":"timeseries","targets":[
                    {"queryType":"traceql","query":"{} | rate()"},
                    {"queryType":"traceql","query":"{} | rate()","metricsQueryType":"unknown"},
                    {"queryType":"traceql","query":"{} | rate()","metricsQueryType":{}},
                    {"queryType":"traceql","query":"{} | rate()","hide":true},
                    {"queryType":"traceql","datasource":{"type":"custom"},"query":"{} | rate()"}
                  ]}]}"""));
        assertEquals(1, converted.widgets().size());
        assertEquals(2, converted.warnings().size());
        assertWarned(converted, "expected range or instant");
        assertEquals(List.of(List.of("traceql", "{} | rate()")), sources(converted));
    }

    private static final Variables VARIABLES = new Variables(Map.of(), Map.of("svc", new Selection("\"web\"", "\"web\""),
            "big", new Selection("x".repeat(10_000), "")));

    private static TempoTarget.Source convert(String query) throws Exception {
        return TempoTarget.convert(new GrafanaDocument.Target("", RawJson.of(query), null, null, null, false, "", null),
                VARIABLES);
    }

    @Test
    void aWholeStringTakesTheSavedSelection() throws Exception {
        TempoTarget.Source exact = convert("{name = `$svc`} | rate()");
        assertEquals("{name = \"web\"} | rate()", exact.fields().get("query"));
        assertEquals(List.of("$svc"), exact.pinned());
        assertEquals("{name =~ \"web\"} | rate()", convert("{name =~ `[[svc:regex]]`} | rate()").fields().get("query"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{name = `$missing`} | rate()", "{name =~ `[[missing:regex]]`} | rate()",
            "{name = `[[svc:raw]]`} | rate()", "{name =~ \"$svc.*\"} | rate()", "{name = \"$big\" || name = \"$big\"} | rate()"})
    void whatCannotBeBoundIsSkipped(String query) {
        assertThrows(SkippedException.class, () -> convert(query));
    }
}
