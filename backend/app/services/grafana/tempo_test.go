package grafana

import (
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
