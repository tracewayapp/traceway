package grafana

import (
	"encoding/json"
	"strings"
	"testing"
)

const nodeExporterFixture = `{
  "title": "Node Overview",
  "description": "Host health",
  "panels": [
    {
      "type": "row",
      "title": "Network",
      "panels": [
        {
          "type": "timeseries",
          "title": "Receive Throughput",
          "gridPos": {"h": 8, "w": 12},
          "fieldConfig": {"defaults": {"unit": "bytes"}},
          "targets": [
            {
              "expr": "sum by (instance) (rate(node_network_receive_bytes_total{device!=\"lo\",job=\"node\"}[5m]))",
              "datasource": {"type": "prometheus"}
            }
          ]
        }
      ]
    },
    {
      "type": "timeseries",
      "title": "Requests",
      "targets": [
        {"expr": "sum by (instance) (rate(http_requests_total{instance=~\"$instance\",job=\"api\"}[$__rate_interval]))"}
      ]
    },
    {
      "type": "stat",
      "title": "Load 1m",
      "gridPos": {"h": 4, "w": 6},
      "targets": [
        {"expr": "node_load1{instance=\"web-1\"}"}
      ]
    },
    {
      "type": "gauge",
      "title": "Memory Available",
      "gridPos": {"h": 8, "w": 18},
      "fieldConfig": {"defaults": {"unit": "percent"}},
      "targets": [
        {"expr": "avg(node_memory_MemAvailable_percent)"},
        {"expr": "node_hidden_metric", "hide": true}
      ]
    },
    {
      "type": "table",
      "title": "Recent Logs",
      "targets": [
        {"expr": "{app=\"web\"}", "datasource": {"type": "loki"}}
      ]
    },
    {
      "type": "text",
      "title": "Notes"
    }
  ]
}`

type sourceShape struct {
	Type        string            `json:"type"`
	Query       string            `json:"query"`
	Name        string            `json:"name"`
	Aggregation string            `json:"aggregation"`
	TagFilters  map[string]string `json:"tagFilters"`
	GroupBy     string            `json:"groupBy"`
}

type configShape struct {
	Sources []sourceShape `json:"sources"`
	Unit    string        `json:"unit"`
	Max     *float64      `json:"max"`
	ColSpan int           `json:"colSpan"`
	Size    string        `json:"size"`
}

func parseConfig(t *testing.T, raw json.RawMessage) configShape {
	t.Helper()
	var cfg configShape
	if err := json.Unmarshal(raw, &cfg); err != nil {
		t.Fatalf("config does not parse: %v", err)
	}
	return cfg
}

func hasWarningContaining(warnings []string, substr string) bool {
	for _, w := range warnings {
		if strings.Contains(w, substr) {
			return true
		}
	}
	return false
}

func TestConvertNodeExporterDashboard(t *testing.T) {
	result, err := Convert([]byte(nodeExporterFixture))
	if err != nil {
		t.Fatalf("Convert: %v", err)
	}

	if result.Name != "Node Overview" || result.Description != "Host health" {
		t.Errorf("unexpected name/description: %q / %q", result.Name, result.Description)
	}

	if len(result.Definition.Widgets) != 4 {
		names := []string{}
		for _, w := range result.Definition.Widgets {
			names = append(names, w.Title)
		}
		t.Fatalf("expected 4 widgets, got %d: %v", len(result.Definition.Widgets), names)
	}

	network := result.Definition.Widgets[0]
	if network.Title != "Receive Throughput" || network.WidgetType != "line_chart" {
		t.Errorf("unexpected first widget: %+v", network)
	}
	cfg := parseConfig(t, network.Config)
	if len(cfg.Sources) != 1 {
		t.Fatalf("expected 1 source, got %d", len(cfg.Sources))
	}
	if src := cfg.Sources[0]; src.Type != "promql" || src.Query != `sum by (instance) (rate(node_network_receive_bytes_total{device!="lo",job="node"}[5m]))` {
		t.Errorf("a Prometheus query must be kept as PromQL: %+v", src)
	}
	if cfg.Unit != "By" {
		t.Errorf("unit = %q", cfg.Unit)
	}
	if cfg.ColSpan != 2 || cfg.Size != "md" {
		t.Errorf("layout = colSpan %d size %q", cfg.ColSpan, cfg.Size)
	}

	// A matcher on a template variable is dropped; the query stays PromQL.
	requests := parseConfig(t, result.Definition.Widgets[1].Config).Sources[0]
	if requests.Type != "promql" || requests.Query != `sum by (instance) (rate(http_requests_total{job="api"}[$__rate_interval]))` {
		t.Errorf("source = %+v", requests)
	}

	stat := result.Definition.Widgets[2]
	if stat.WidgetType != "single_value" {
		t.Errorf("stat widget type = %q", stat.WidgetType)
	}
	statCfg := parseConfig(t, stat.Config)
	if src := statCfg.Sources[0]; src.Type != "promql" || src.Query != `node_load1{instance="web-1"}` || src.Aggregation != "" {
		t.Errorf("stat source = %+v", src)
	}
	if statCfg.ColSpan != 1 || statCfg.Size != "sm" {
		t.Errorf("stat layout = colSpan %d size %q", statCfg.ColSpan, statCfg.Size)
	}

	gauge := result.Definition.Widgets[3]
	if gauge.WidgetType != "gauge" {
		t.Errorf("gauge widget type = %q", gauge.WidgetType)
	}
	gaugeCfg := parseConfig(t, gauge.Config)
	if len(gaugeCfg.Sources) != 1 {
		t.Fatalf("hidden target should be skipped, got %d sources", len(gaugeCfg.Sources))
	}
	if gaugeCfg.Sources[0].Query != "avg(node_memory_MemAvailable_percent)" {
		t.Errorf("gauge source = %+v", gaugeCfg.Sources[0])
	}
	if gaugeCfg.Unit != "%" || gaugeCfg.ColSpan != 3 {
		t.Errorf("gauge unit/colSpan = %q / %d", gaugeCfg.Unit, gaugeCfg.ColSpan)
	}

	seen := map[string]bool{}
	for _, w := range result.Definition.Widgets {
		if w.Id == "" || seen[w.Id] {
			t.Errorf("widget %q has missing or duplicate id %q", w.Title, w.Id)
		}
		seen[w.Id] = true
	}

	if !hasWarningContaining(result.Warnings, `Dropped instance=~"$instance"`) {
		t.Errorf("expected the dropped variable matcher to be named, got %v", result.Warnings)
	}
	if !hasWarningContaining(result.Warnings, "Skipped a Loki query") {
		t.Errorf("expected the Loki log query to be skipped, got %v", result.Warnings)
	}
	if !hasWarningContaining(result.Warnings, "unsupported panel type") {
		t.Errorf("expected an unsupported panel warning, got %v", result.Warnings)
	}
}

// A variable used anywhere but a label matcher cannot be dropped, so the query is
// unwrapped into a metric source.
func TestConvertUnwrapsAQueryWhoseVariableIsNotAMatcher(t *testing.T) {
	doc := `{"title": "Vars", "panels": [{"type": "timeseries", "title": "Requests", "targets": [
		{"expr": "sum by (instance) (rate(http_requests_total{job=\"api\", instance=~\"$instance\"}[$interval]))"}]}]}`
	result, err := Convert([]byte(doc))
	if err != nil {
		t.Fatal(err)
	}
	src := parseConfig(t, result.Definition.Widgets[0].Config).Sources[0]
	if src.Type != "metric" || src.Name != "http_requests_total" || src.Aggregation != "sum" || src.GroupBy != "instance" || src.TagFilters["job"] != "api" {
		t.Errorf("fallback source = %+v", src)
	}
	if _, hasInstance := src.TagFilters["instance"]; hasInstance {
		t.Errorf("a regex matcher should be dropped, got %v", src.TagFilters)
	}
	for _, want := range []string{"is not a variable", "rate", "only exact matches"} {
		if !hasWarningContaining(result.Warnings, want) {
			t.Errorf("expected a warning about %q, got %v", want, result.Warnings)
		}
	}
}

func TestConvertUnwrapsARangeVectorQuery(t *testing.T) {
	doc := `{"title": "Raw", "panels": [{"type": "table", "title": "Raw", "targets": [{"expr": "up{job=\"api\"}[5m]"}]}]}`
	result, err := Convert([]byte(doc))
	if err != nil {
		t.Fatal(err)
	}
	if len(result.Definition.Widgets) != 1 {
		t.Fatalf("expected the panel to convert, warnings %v", result.Warnings)
	}
	src := parseConfig(t, result.Definition.Widgets[0].Config).Sources[0]
	if src.Type != "metric" || src.Name != "up" {
		t.Errorf("a range vector cannot be a PromQL source, got %+v", src)
	}
	if !hasWarningContaining(result.Warnings, "range vector") {
		t.Errorf("expected a warning about the range vector, got %v", result.Warnings)
	}
}

func TestConvertApiWrappedDashboard(t *testing.T) {
	wrapped := `{"dashboard": {"title": "Wrapped", "panels": [{"type": "timeseries", "title": "CPU", "targets": [{"expr": "node_cpu_seconds_total"}]}]}}`
	result, err := Convert([]byte(wrapped))
	if err != nil {
		t.Fatalf("Convert: %v", err)
	}
	if result.Name != "Wrapped" || len(result.Definition.Widgets) != 1 {
		t.Errorf("unexpected result: name %q, %d widgets", result.Name, len(result.Definition.Widgets))
	}
}

// Grafana's percentunit is a 0-1 ratio and percent is 0-100. A gauge without a max
// is drawn on a 0-100 scale, so a ratio needs its own.
func TestConvertPercentUnits(t *testing.T) {
	tests := []struct {
		panelType, unit string
		wantUnit        string
		wantMax         float64
	}{
		{"timeseries", "percentunit", "1", 0},
		{"stat", "percentunit", "1", 0},
		{"gauge", "percentunit", "1", 1},
		{"bargauge", "percentunit", "1", 1},
		{"timeseries", "percent", "%", 0},
		{"gauge", "percent", "%", 0},
		{"gauge", "short", "", 0},
	}
	for _, tt := range tests {
		t.Run(tt.panelType+"/"+tt.unit, func(t *testing.T) {
			raw := `{"panels": [{"type": "` + tt.panelType + `", "title": "Availability", "fieldConfig": {"defaults": {"unit": "` + tt.unit + `"}}, "targets": [{"expr": "avg(up)"}]}]}`
			result, err := Convert([]byte(raw))
			if err != nil {
				t.Fatalf("Convert: %v", err)
			}
			if len(result.Definition.Widgets) != 1 {
				t.Fatalf("got %d widgets, warnings %v", len(result.Definition.Widgets), result.Warnings)
			}
			cfg := parseConfig(t, result.Definition.Widgets[0].Config)
			if cfg.Unit != tt.wantUnit {
				t.Errorf("unit = %q, want %q", cfg.Unit, tt.wantUnit)
			}
			switch {
			case tt.wantMax == 0 && cfg.Max != nil:
				t.Errorf("max = %v, want none", *cfg.Max)
			case tt.wantMax != 0 && (cfg.Max == nil || *cfg.Max != tt.wantMax):
				t.Errorf("max = %v, want %v", cfg.Max, tt.wantMax)
			}
		})
	}
}

func TestConvertRejectsInvalidJSON(t *testing.T) {
	if _, err := Convert([]byte("not json")); err == nil {
		t.Fatal("expected an error for invalid JSON")
	}
}

func TestConvertKeepsLegendsAndDataSourcesOfNewerExports(t *testing.T) {
	doc := `{"title": "Newer", "panels": [
		{"type": "timeseries", "title": "Auto legend", "targets": [{"expr": "up", "legendFormat": "__auto"}]},
		{"type": "timeseries", "title": "Loki panel", "datasource": {"type": "loki", "uid": "l"}, "targets": [{"expr": "rate({job=\"x\"}[5m])"}]},
		{"type": "timeseries", "title": "Elastic panel", "datasource": {"type": "elasticsearch", "uid": "e"}, "targets": [{"expr": "status:500"}]},
		{"type": "timeseries", "title": "Old variables", "targets": [{"expr": "up{instance=~\"[[instance]]\"}"}]}
	]}`
	result, err := Convert([]byte(doc))
	if err != nil {
		t.Fatalf("Convert: %v", err)
	}
	cfg := parseConfig(t, result.Definition.Widgets[0].Config)
	if raw := string(result.Definition.Widgets[0].Config); strings.Contains(raw, "__auto") {
		t.Fatalf("__auto is Grafana's default legend, not a label: %s", raw)
	}
	if cfg.Sources[0].Type != "promql" {
		t.Fatalf("%+v", cfg.Sources)
	}
	if !hasWarningContaining(result.Warnings, "only Prometheus, Loki and Tempo queries") {
		t.Fatalf("a target of an Elasticsearch panel must be skipped: %v", result.Warnings)
	}
	loki := false
	for _, w := range result.Definition.Widgets {
		switch w.Title {
		case "Loki panel":
			src := parseConfig(t, w.Config).Sources[0]
			if src.Type != "logql" || src.Query != `rate({job="x"}[5m])` {
				t.Fatalf("a Loki metric query must stay LogQL: %+v", src)
			}
			loki = true
		case "Elastic panel":
			t.Fatalf("the Elasticsearch panel was converted: %s", w.Config)
		}
	}
	if !loki {
		t.Fatalf("the Loki panel was not converted: %v", result.Warnings)
	}
	if !hasWarningContaining(result.Warnings, `Dropped instance=~"[[instance]]"`) {
		t.Fatalf("a [[var]] matcher must be dropped and reported: %v", result.Warnings)
	}
}

func TestDropVariableMatchers(t *testing.T) {
	cases := []struct {
		expr, want string
		dropped    []string
	}{
		{`up{window="$__interval", instance="$instance"}`, `up{window="$__interval"}`, []string{`instance="$instance"`}},
		{`up{window="${__rate_interval_ms}",instance="${instance}"}`, `up{window="${__rate_interval_ms}"}`, []string{`instance="${instance}"`}},
		{`up{job="foo,}",instance="$instance"}`, `up{job="foo,}"}`, []string{`instance="$instance"`}},
		{`up{instance="$instance", job="a,b"}`, `up{job="a,b"}`, []string{`instance="$instance"`}},
		{`rate(x{job="api"}[${__interval}])`, `rate(x{job="api"}[${__interval}])`, nil},
		{`label_replace(up{a="$a"}, "d", "{$1}", "s", "(.*)")`, `label_replace(up{}, "d", "{$1}", "s", "(.*)")`, []string{`a="$a"`}},
	}
	for _, c := range cases {
		got, dropped, _ := (dashboardVariables{}).rewriteMatchers(c.expr)
		if got != c.want || strings.Join(dropped, "|") != strings.Join(c.dropped, "|") {
			t.Errorf("dropVariableMatchers(%s) = %s %v, want %s %v", c.expr, got, dropped, c.want, c.dropped)
		}
	}
}

func TestMixedExportWithSavedSelections(t *testing.T) {
	doc := `{"__inputs":[{"name":"DS_LOGS","type":"datasource","pluginId":"loki"}],
 "templating":{"list":[{"type":"query","name":"service","current":{"value":"api.prod"}},
 {"name":"env","current":{"value":["prod","canary"]}},{"name":"metrics","type":"datasource","query":"prometheus"}]},
 "panels":[{"type":"timeseries","datasource":{"type":"mixed"},"targets":[
 {"datasource":"${DS_LOGS}","expr":"sum(count_over_time({service_name=~\"$service\",env=~\"${env:regex}\"}[$__auto]))"},
 {"datasource":{"uid":"$metrics"},"expr":"sum(queue_depth{server_name=\"[[service]]\"})"},
 {"datasource":"Loki","expr":"sum(rate({service_name=\"api\",region=~\"$unavailable\"}[1m]))"},
 {"datasource":"Loki","expr":"{service_name=\"api\"}"}
 ]}]}`
	result, err := Convert([]byte(doc))
	if err != nil || len(result.Definition.Widgets) != 1 {
		t.Fatalf("%v %v", result, err)
	}
	sources := parseConfig(t, result.Definition.Widgets[0].Config).Sources
	if len(sources) != 3 || sources[0].Type != "logql" || sources[0].Query != `sum(count_over_time({service_name=~"api\\.prod", env=~"prod|canary"}[$__auto]))` || sources[1].Type != "promql" || sources[1].Query != `sum(queue_depth{server_name="api.prod"})` || sources[2].Query != `sum(rate({service_name="api"}[1m]))` {
		t.Fatalf("sources %+v, warnings %v", sources, result.Warnings)
	}
	for _, want := range []string{"saved selection", "Dropped region", "Skipped a Loki query"} {
		if !hasWarningContaining(result.Warnings, want) {
			t.Errorf("missing %s: %v", want, result.Warnings)
		}
	}
}
