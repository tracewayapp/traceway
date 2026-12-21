package grafana

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestConvertTempoPanels(t *testing.T) {
	doc := `{"title": "Traces",
		"templating": {"list": [{"name": "service", "type": "query", "current": {"value": "checkout"}}, {"name": "route", "type": "query", "current": {"value": "$__all"}}]},
		"panels": [
		{"type": "timeseries", "title": "Error rate", "datasource": {"type": "tempo", "uid": "t"},
			"targets": [{"queryType": "traceql", "query": "{ resource.service.name = \"$service\" && status = error } | rate()", "legendFormat": "errors"}]},
		{"type": "table", "title": "Slow traces", "datasource": {"type": "tempo", "uid": "t"},
			"targets": [{"queryType": "traceql", "query": "{ duration > 1s }"}]},
		{"type": "timeseries", "title": "Builder", "datasource": {"type": "tempo", "uid": "t"},
			"targets": [{"queryType": "traceqlSearch", "query": "{}"}]},
		{"type": "timeseries", "title": "By route", "datasource": {"type": "tempo", "uid": "t"},
			"targets": [{"queryType": "traceql", "query": "{ span.http.route =~ \"$route\" } | rate()"}]}
	]}`
	result, err := Convert([]byte(doc))
	if err != nil {
		t.Fatal(err)
	}
	if len(result.Definition.Widgets) != 1 || result.Definition.Widgets[0].Title != "Error rate" {
		t.Fatalf("widgets %+v, warnings %v", result.Definition.Widgets, result.Warnings)
	}
	src := parseConfig(t, result.Definition.Widgets[0].Config).Sources[0]
	if src.Type != "traceql" || src.Query != `{ resource.service.name = "checkout" && status = error } | rate()` || !strings.Contains(string(result.Definition.Widgets[0].Config), `"label":"errors"`) {
		t.Fatalf("source %+v", src)
	}
	for _, want := range []string{"Fixed $service", "searches traces", "written as text", "without a saved selection"} {
		if !hasWarningContaining(result.Warnings, want) {
			t.Errorf("no warning containing %q in %v", want, result.Warnings)
		}
	}
	for _, w := range result.Warnings {
		if strings.Contains(w, "only Prometheus") {
			t.Errorf("a Tempo target must not be skipped as another data source: %s", w)
		}
	}
}

func TestTempoVariableBounds(t *testing.T) {
	v := dashboardVariables{values: map[string]selection{"svc": {exact: "\"web\"", pattern: "\"web\""}, "big": {exact: strings.Repeat("x", 10000)}}}
	target := func(query string) grafanaTarget {
		raw, _ := json.Marshal(query)
		return grafanaTarget{Query: raw}
	}
	src, w := v.convertTempoTarget(target("{name = `$svc`} | rate()"), "panel")
	if src == nil || !strings.Contains(src["query"].(string), "\"web\"") || !strings.Contains(w, "Fixed") {
		t.Fatal(src, w)
	}
	if src, w := v.convertTempoTarget(target("{name =~ `[[svc:regex]]`} | rate()"), "panel"); src == nil || src["query"] != `{name =~ "web"} | rate()` || !strings.Contains(w, "Fixed") {
		t.Fatal(src, w)
	}
	for _, q := range []string{"{name = `$missing`} | rate()", "{name =~ `[[missing:regex]]`} | rate()", "{name = `[[svc:raw]]`} | rate()", "{name =~ \"$svc.*\"} | rate()", "{name = \"$big\" || name = \"$big\"} | rate()"} {
		if src, w := v.convertTempoTarget(target(q), "panel"); src != nil || !strings.Contains(w, "Skipped") {
			t.Fatal(q, w)
		}
	}
}

func TestConvertMixedTempoTargets(t *testing.T) {
	doc := `{
	  "__inputs":[{"name":"DS_TRACES","type":"datasource","pluginId":"tempo"}],
	  "templating":{"list":[
	    {"name":"env","current":{"value":["prod.east","canary"]}},
	    {"name":"service","current":{"value":"api"}},
	    {"name":"traces","type":"datasource","query":"tempo"}
	  ]},
	  "panels":[{"type":"timeseries","datasource":{"type":"mixed"},"targets":[
	    {"datasource":{"type":"custom"},"query":{"mode":"sql"},"queryType":3},
	    {"datasource":"Prometheus","expr":"up{job=\"$service\"}"},
	    {"datasource":"Loki","expr":"sum(rate({service_name=\"$service\"}[1m]))"},
	    {"datasource":"${DS_TRACES}","query":"{ span.env =~ \"${env:regex}\" } | rate()"},
	    {"datasource":{"uid":"$traces"},"query":"{ name != \"[[service]]\" } | count_over_time()"},
	    {"datasource":"Tempo","query":"{ name = \"prefix-$service\" } | rate()"},
	    {"datasource":"Tempo","query":{"mode":"builder"}}
	  ]}]} `
	result, err := Convert([]byte(doc))
	if err != nil || len(result.Definition.Widgets) != 1 {
		t.Fatalf("mixed import: %+v, %v", result, err)
	}
	sources := parseConfig(t, result.Definition.Widgets[0].Config).Sources
	if len(sources) != 4 ||
		sources[0].Type != "promql" || sources[0].Query != `up{job="api"}` ||
		sources[1].Type != "logql" || sources[1].Query != `sum(rate({service_name="api"}[1m]))` ||
		sources[2].Type != "traceql" || sources[2].Query != `{ span.env =~ "prod\\.east|canary" } | rate()` ||
		sources[3].Type != "traceql" || sources[3].Query != `{ name != "api" } | count_over_time()` {
		t.Fatalf("sources %+v, warnings %v", sources, result.Warnings)
	}
	for _, want := range []string{"embedded variable", "only TraceQL queries written as text"} {
		if !hasWarningContaining(result.Warnings, want) {
			t.Errorf("missing %s: %v", want, result.Warnings)
		}
	}
}

func TestTempoTargetModeAndMissingDatasource(t *testing.T) {
	doc := `{"panels":[{"type":"timeseries","targets":[
		{"queryType":"traceql","query":"{} | rate()"},
		{"queryType":"traceql","query":"{} | rate()","metricsQueryType":"unknown"},
		{"queryType":"traceql","query":"{} | rate()","metricsQueryType":{}},
		{"queryType":"traceql","query":"{} | rate()","hide":true},
		{"queryType":"traceql","datasource":{"type":"custom"},"query":"{} | rate()"}
	]}]}`
	result, err := Convert([]byte(doc))
	if err != nil || len(result.Definition.Widgets) != 1 || len(result.Warnings) != 2 || !hasWarningContaining(result.Warnings, "expected range or instant") {
		t.Fatalf("modes: %+v, %v", result, err)
	}
	sources := parseConfig(t, result.Definition.Widgets[0].Config).Sources
	if len(sources) != 1 || sources[0].Type != "traceql" || sources[0].Query != "{} | rate()" {
		t.Fatalf("sources: %+v", sources)
	}
}
