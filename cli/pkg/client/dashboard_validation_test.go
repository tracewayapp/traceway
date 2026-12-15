package client

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestValidateDashboardImport(t *testing.T) {
	valid := `{"schemaVersion":1,"name":"Worker","widgets":[{"id":"queue","title":"Queue","widgetType":"line_chart","config":{"sources":[{"type":"metric","name":"queue.depth","aggregation":"max"}]}}]}`
	for _, data := range []string{valid, `{"schemaVersion":1,"dashboards":[` + valid + `]}`, `{"name":"Empty","widgets":[]}`} {
		if err := ValidateDashboardImport(json.RawMessage(data), "create"); err != nil {
			t.Fatal(err)
		}
	}
	for _, data := range []string{
		`null`, `[]`, `{}`, `{"name":"Missing widgets"}`, `{"schemaVersion":1,"dashboards":[]}`,
		strings.Replace(valid, `"schemaVersion":1`, `"schemaVersion":2`, 1),
		strings.Replace(valid, `"name":"Worker"`, `"name":" "`, 1),
		strings.Replace(valid, `"title":"Queue"`, `"title":" "`, 1),
		strings.Replace(valid, `"line_chart"`, `"pie"`, 1),
		strings.Replace(valid, `"type":"metric"`, `"type":"sql"`, 1),
		strings.Replace(valid, `"name":"queue.depth"`, `"name":""`, 1),
		strings.Replace(valid, `"aggregation":"max"`, `"aggregation":"median"`, 1),
		strings.Replace(valid, `"sources":[{"type":"metric","name":"queue.depth","aggregation":"max"}]`, `"sources":[]`, 1),
	} {
		if err := ValidateDashboardImport(json.RawMessage(data), "create"); err == nil {
			t.Errorf("accepted %s", data)
		}
	}
	if err := ValidateDashboardImport(json.RawMessage(valid), "replace"); err == nil {
		t.Fatal("accepted invalid mode")
	}

	promql := strings.Replace(valid, `{"type":"metric","name":"queue.depth","aggregation":"max"}`, `{"type":"promql","query":"sum(rate(http_server_requests[$__rate_interval]))"}`, 1)
	logql := strings.Replace(valid, `{"type":"metric","name":"queue.depth","aggregation":"max"}`, `{"type":"logql","query":"sum(count_over_time({service_name=\"api\"}[$__auto]))"}`, 1)
	traceql := strings.Replace(valid, `{"type":"metric","name":"queue.depth","aggregation":"max"}`, `{"type":"traceql","instant":true,"query":"{ status = error } | rate() by (resource.service.name)"}`, 1)
	if err := ValidateDashboardImport(json.RawMessage(traceql), "create"); err != nil {
		t.Fatalf("rejected a traceql source: %v", err)
	}
	if err := ValidateDashboardImport(json.RawMessage(strings.Replace(traceql, `"instant":true`, `"instant":"true"`, 1)), "create"); err == nil {
		t.Fatal("accepted a non-boolean instant setting")
	}
	if err := ValidateDashboardImport(json.RawMessage(logql), "create"); err != nil {
		t.Fatalf("rejected a logql source: %v", err)
	}
	if err := ValidateDashboardImport(json.RawMessage(promql), "create"); err != nil {
		t.Fatalf("rejected a promql source: %v", err)
	}
	if err := ValidateDashboardImport(json.RawMessage(strings.Replace(promql, `"query":"sum(rate(http_server_requests[$__rate_interval]))"`, `"query":" "`, 1)), "create"); err == nil {
		t.Fatal("accepted a promql source without a query")
	}
	rating := `{"name":"D","widgets":[{"title":"R","widgetType":"rating_bar","config":{"sources":[{"type":"promql","query":"up"}]}}]}`
	if err := ValidateDashboardImport(json.RawMessage(rating), "create"); err == nil || !strings.Contains(err.Error(), "metric sources only") {
		t.Fatalf("accepted a promql source in a rating_bar: %v", err)
	}
}

func TestValidateDashboardImportLimitsAndChartTypes(t *testing.T) {
	widget := map[string]any{"title": "Signal", "widgetType": "line_chart", "config": map[string]any{"sources": []any{map[string]any{"type": "metric", "name": "signal", "aggregation": "last"}}}}
	doc := map[string]any{"schemaVersion": 1, "name": "Signals", "widgets": []any{widget}}
	check := func(valid bool) {
		t.Helper()
		data, err := json.Marshal(doc)
		if err != nil {
			t.Fatal(err)
		}
		if err := ValidateDashboardImport(data, "upsert"); (err == nil) != valid {
			t.Fatalf("valid=%v: %v", valid, err)
		}
	}
	for _, chart := range []string{"line_chart", "area_chart", "stacked_area", "bar_chart", "single_value", "gauge", "table"} {
		widget["widgetType"] = chart
		check(true)
	}
	widgets := make([]any, 101)
	for i := range widgets {
		widgets[i] = widget
	}
	doc["widgets"] = widgets
	check(false)
	doc["widgets"] = widgets[:100]
	check(true)
	doc["widgets"] = []any{widget}
	doc["name"] = strings.Repeat("x", 101)
	check(false)
	doc["name"] = "Signals"
	widget["config"].(map[string]any)["extra"] = strings.Repeat("x", 32*1024)
	check(false)
}

// The built-in Web Performance template charts p75 and good-ratio shares in
// rating_bar and breakdown_table widgets; an agent must be able to import it.
func TestValidateDashboardImportAcceptsDistributionWidgets(t *testing.T) {
	doc := `{"schemaVersion":1,"name":"Web Performance","widgets":[
		{"title":"INP","widgetType":"rating_bar","config":{"sources":[{"type":"metric","name":"browser.web_vital.inp","aggregation":"count","groupBy":"rating"}]}},
		{"title":"Slowest pages","widgetType":"breakdown_table","config":{"sources":[{"type":"metric","name":"browser.web_vital.lcp","aggregation":"p75","groupBy":"url.path"}]}},
		{"title":"INP p90","widgetType":"line_chart","config":{"sources":[{"type":"metric","name":"browser.web_vital.inp","aggregation":"p90"},{"type":"metric","name":"browser.web_vital.inp","aggregation":"good_ratio"}]}}
	]}`
	if err := ValidateDashboardImport(json.RawMessage(doc), "create"); err != nil {
		t.Fatal(err)
	}
}
