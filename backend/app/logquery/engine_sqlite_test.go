//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package logquery

import (
	"context"
	"fmt"
	"math"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

// t0 is when the test logs start. Every line is a quarter second past its ten
// seconds, so that bucket edges are checked below the second.
var t0 = time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)

const testLines = 180

func testRecords(projectId uuid.UUID) []models.LogRecord {
	var records []models.LogRecord
	for i := 0; i < testLines; i++ {
		at := t0.Add(time.Duration(i)*10*time.Second + 250*time.Millisecond)
		status, route, severity, text, msg := 200, "/home", uint8(9), "INFO", "ok"
		if i%6 == 0 {
			status, route, severity, text, msg = 500, "/checkout", 17, "ERROR", "request failed with error"
		}
		records = append(records, models.LogRecord{
			Id: uuid.New(), ProjectId: projectId, Timestamp: at,
			TraceId: fmt.Sprintf("%032x", i), SpanId: fmt.Sprintf("%016x", i),
			SeverityText: text, SeverityNumber: severity, ServiceName: "api",
			Body:               fmt.Sprintf(`{"msg":%q,"status":%d,"latency":"%dms","route":%q}`, msg, status, 10*(i%10)+10, route),
			ResourceAttributes: map[string]string{"service.name": "api", "host.name": "h1", "region": "eu"},
			LogAttributes:      map[string]string{"http.route": route, "user.id": fmt.Sprint(i % 3)},
			ScopeName:          "api.handler",
		})
		if i%2 == 0 {
			records = append(records, models.LogRecord{
				Id: uuid.New(), ProjectId: projectId, Timestamp: at.Add(time.Second),
				SeverityText: "WARNING", SeverityNumber: 13, ServiceName: "web",
				Body:               fmt.Sprintf("level=warn msg=\"slow page\" took=%dms size=%dKB \x1b[31mred\x1b[0m", 100*(i%4+1), i%5+1),
				ResourceAttributes: map[string]string{"service.name": "web", "host.name": "h2", "region": "us"},
			})
		}
	}
	records = append(records, models.LogRecord{Id: uuid.New(), ProjectId: projectId, Timestamp: t0.Add(5 * time.Minute), Body: "orphan line"})
	return records
}

func setupLogs(t *testing.T) (uuid.UUID, []models.LogRecord) {
	t.Helper()
	dbtest.SetupSQLite(t)
	projectId := uuid.New()
	records := testRecords(projectId)
	other := testRecords(uuid.New())
	if err := telemetry.LogRecordRepository.InsertAsync(context.Background(), append(records, other...)); err != nil {
		t.Fatal(err)
	}
	return projectId, records
}

func runLogs(t *testing.T, projectId uuid.UUID, query string, limit int, forward bool) *LogsResult {
	t.Helper()
	expr, err := ParseLogExpr(query)
	if err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	res, err := RunLogs(context.Background(), LogsRequest{ProjectId: projectId, Expr: expr, Start: t0, End: t0.Add(time.Hour), Limit: limit, Forward: forward})
	if err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	return res
}

func TestLogQueryReadsNewestFirst(t *testing.T) {
	projectId, _ := setupLogs(t)
	res := runLogs(t, projectId, `{service_name="api"} |= "error"`, 5, false)
	if len(res.Entries) != 5 {
		t.Fatalf("got %d entries", len(res.Entries))
	}
	for i, e := range res.Entries {
		want := t0.Add(time.Duration(174-6*i)*10*time.Second + 250*time.Millisecond)
		if !e.Time.Equal(want) {
			t.Fatalf("entry %d at %s, want %s", i, e.Time, want)
		}
	}
	e := res.Entries[0]
	if got := e.Stream.String(); got != `{host_name="h1", region="eu", service_name="api"}` {
		t.Fatalf("stream labels %s", got)
	}
	if e.Meta.Get("detected_level") != "error" || e.Meta.Get("http_route") != "/checkout" || e.Meta.Get("trace_id") == "" || e.Meta.Get("scope_name") != "api.handler" {
		t.Fatalf("structured metadata %s", e.Meta)
	}

	forward := runLogs(t, projectId, `{service_name="api"} |= "error"`, 2, true)
	if !forward.Entries[0].Time.Equal(t0.Add(250*time.Millisecond)) || !forward.Entries[1].Time.Equal(t0.Add(60*time.Second+250*time.Millisecond)) {
		t.Fatalf("forward read %v", forward.Entries)
	}

	unknown := runLogs(t, projectId, `{service_name="unknown_service"}`, 10, false)
	if len(unknown.Entries) != 1 || unknown.Entries[0].Line != "orphan line" {
		t.Fatalf("unknown service %+v", unknown.Entries)
	}
}

func TestLogQueryPipeline(t *testing.T) {
	projectId, _ := setupLogs(t)
	for _, tc := range []struct {
		query string
		count int
		check func(Entry) string
	}{
		{`{service_name="api"} | json | status >= 500`, 30, func(e Entry) string {
			if e.Parsed.Get("route") != "/checkout" || e.Parsed.Get("msg") == "" {
				return "parsed " + e.Parsed.String()
			}
			return ""
		}},
		{`{service_name="api"} | json | latency > 80ms and status == 200`, 30, nil},
		{`{service_name="api"} | json code="status" | code="500"`, 30, nil},
		{`{service_name="api"} | json | line_format "{{.status}} {{.route | ToUpper}}" |= "500 /CHECKOUT"`, 30, func(e Entry) string {
			if e.Line != "500 /CHECKOUT" {
				return "line " + e.Line
			}
			return ""
		}},
		{`{service_name="api"} | json | label_format path=route, code="x{{.status}}" | code="x500"`, 30, func(e Entry) string {
			if e.Parsed.Get("route") != "" || e.Parsed.Get("path") != "/checkout" {
				return "labels " + e.Parsed.String()
			}
			return ""
		}},
		{`{service_name="api"} | json | keep service_name, status`, 180, func(e Entry) string {
			if e.Stream.String() != `{service_name="api"}` || !e.Meta.IsEmpty() || e.Parsed.Get("status") == "" || e.Parsed.Len() != 1 {
				return fmt.Sprintf("kept %s %s %s", e.Stream, e.Meta, e.Parsed)
			}
			return ""
		}},
		{`{service_name="api"} | drop host_name, trace_id`, 180, func(e Entry) string {
			if e.Stream.Get("host_name") != "" || e.Meta.Get("trace_id") != "" {
				return "dropped " + e.Stream.String()
			}
			return ""
		}},
		{`{service_name="web"} | decolorize | logfmt | took >= 300ms`, 45, func(e Entry) string {
			if strings.Contains(e.Line, "\x1b") || e.Parsed.Get("msg") != "slow page" {
				return "line " + e.Line
			}
			return ""
		}},
		{`{service_name="web"} | logfmt | size > 3KB`, 36, nil},
		{`{service_name="web"} | logfmt | level_extracted="warn" or level="warn"`, 90, nil},
		{`{service_name="web"} | pattern "level=<lvl> msg=<_> took=<took> <_>" | took="100ms"`, 45, nil},
		{`{service_name="web"} |> "level=warn <_> took=300ms <_>"`, 45, nil},
		{`{service_name="web"} !> "level=warn <_> took=300ms <_>"`, 45, nil},
		{`{service_name="api"} | regexp "\"status\":(?P<code>\\d+)" | code="500"`, 30, nil},
		{`{service_name="api"} | logfmt | __error__="LogfmtParserErr"`, 0, nil},
		{`{service_name="web"} | json | __error__="JSONParserErr"`, 90, nil},
		{`{service_name="web"} | json | __error__=""`, 0, nil},
		{`{region=~"eu|us", detected_level="warn"}`, 90, nil},
		{`{service_name="api"} | user_id="0" | http_route="/home"`, 30, nil},
		{`{service_name="api"} |~ "status\":5\\d\\d" != "health"`, 30, nil},
		{`{service_name="api"} |= "failed" or "nothing"`, 30, nil},
	} {
		res := runLogs(t, projectId, tc.query, MaxLimit, false)
		if len(res.Entries) != tc.count {
			t.Errorf("%s: got %d entries, want %d", tc.query, len(res.Entries), tc.count)
			continue
		}
		if tc.check != nil && len(res.Entries) > 0 {
			if msg := tc.check(res.Entries[0]); msg != "" {
				t.Errorf("%s: %s", tc.query, msg)
			}
		}
	}
}

func runMetric(t *testing.T, projectId uuid.UUID, query string, start, end time.Time, step time.Duration) promql.Matrix {
	t.Helper()
	q, err := Parse(query)
	if err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	var out promql.Matrix
	err = RunMetric(context.Background(), MetricRequest{ProjectId: projectId, Query: q.Metric, Text: query, Start: start, End: end, Step: step}, func(res MetricResult) error {
		switch v := res.Value.(type) {
		case promql.Matrix:
			for _, s := range v {
				out = append(out, promql.Series{Metric: s.Metric.Copy(), Floats: append([]promql.FPoint(nil), s.Floats...)})
			}
		case promql.Vector:
			for _, s := range v {
				out = append(out, promql.Series{Metric: s.Metric.Copy(), Floats: []promql.FPoint{{T: s.T, F: s.F}}})
			}
		case promql.Scalar:
			out = append(out, promql.Series{Floats: []promql.FPoint{{T: v.T, F: v.V}}})
		}
		return nil
	})
	if err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	sort.Slice(out, func(i, j int) bool { return labels.Compare(out[i].Metric, out[j].Metric) < 0 })
	return out
}

// bruteCount counts the records match keeps in each window (t - rng, t] that
// ends at a step of the range.
func bruteCount(records []models.LogRecord, match func(models.LogRecord) bool, start, end time.Time, step, rng time.Duration) []promql.FPoint {
	var out []promql.FPoint
	for t := start; !t.After(end); t = t.Add(step) {
		n := 0
		for _, r := range records {
			if match(r) && r.Timestamp.After(t.Add(-rng)) && !r.Timestamp.After(t) {
				n++
			}
		}
		if n > 0 {
			out = append(out, promql.FPoint{T: t.UnixMilli(), F: float64(n)})
		}
	}
	return out
}

func samePoints(a, b []promql.FPoint) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i].T != b[i].T || !(math.Abs(a[i].F-b[i].F) <= 1e-9) {
			return false
		}
	}
	return true
}

func TestCountOverTimeMatchesABruteCount(t *testing.T) {
	projectId, records := setupLogs(t)
	start, end := t0.Add(2*time.Minute+17*time.Millisecond), t0.Add(31*time.Minute)
	isAPIError := func(r models.LogRecord) bool { return r.ServiceName == "api" && strings.Contains(r.Body, "error") }
	for _, step := range []time.Duration{10 * time.Second, 45 * time.Second, 2 * time.Minute} {
		want := bruteCount(records, isAPIError, start, end, step, time.Minute)
		for _, query := range []string{
			`count_over_time({service_name="api"} |= "error" [1m])`,
			`sum(count_over_time({service_name="api"} |= "error" [1m]))`,
		} {
			got := runMetric(t, projectId, query, start, end, step)
			if len(got) != 1 || !samePoints(got[0].Floats, want) {
				t.Errorf("%s at step %s: got %v, want %v", query, step, got, want)
			}
		}
	}
}

// TestSQLCountMatchesTheLineByLineCount runs every query that SQL can count
// both ways.
func TestSQLCountMatchesTheLineByLineCount(t *testing.T) {
	projectId, _ := setupLogs(t)
	start, end := t0.Add(-3*time.Minute+333*time.Millisecond), t0.Add(33*time.Minute)
	for _, query := range []string{
		`sum(count_over_time({service_name="api"}[1m]))`,
		`sum by (detected_level) (count_over_time({service_name=~"api|web"} |= "e" [5m]))`,
		`sum by (level, detected_level) (count_over_time({service_name=~".+"} | drop __error__ [1m]))`,
		`sum by (service_name, region) (rate({region=~"eu|us"} != "orphan" [2m]))`,
		`sum by (service_name) (bytes_over_time({service_name=~"api|web|unknown_service"}[2m] offset 1m))`,
		`sum(bytes_rate({detected_level=~"warn|error|info"} | detected_level=~"warn|error" [90s]))`,
		`sum by (host) (count_over_time({service_name="web", host!="x"}[1m]))`,
	} {
		for _, step := range []time.Duration{15 * time.Second, 50 * time.Second} {
			countInSQL = true
			sql := runMetric(t, projectId, query, start, end, step)
			countInSQL = false
			lines := runMetric(t, projectId, query, start, end, step)
			countInSQL = true
			if len(sql) == 0 || len(sql) != len(lines) {
				t.Errorf("%s at %s: %d series counted, %d read", query, step, len(sql), len(lines))
				continue
			}
			for i := range sql {
				if !labels.Equal(sql[i].Metric, lines[i].Metric) || !samePoints(sql[i].Floats, lines[i].Floats) {
					t.Errorf("%s at %s: counted %s %v, read %s %v", query, step, sql[i].Metric, sql[i].Floats, lines[i].Metric, lines[i].Floats)
				}
			}
		}
	}
}

func TestMetricQueries(t *testing.T) {
	projectId, _ := setupLogs(t)
	at := t0.Add(30 * time.Minute)
	for _, tc := range []struct {
		query string
		want  string
	}{
		{`vector(1)+vector(1)`, `{} 2`},
		{`min_over_time({service_name="api"} | json | unwrap duration(latency) | latency > 80ms [30m]) by (service_name)`, `{service_name="api"} 0.09`},
		{`sum by (detected_level) (count_over_time({service_name="api"}[30m]))`, `{detected_level="error"} 30; {detected_level="info"} 150`},
		{`count_over_time({service_name="api"} |= "error" [30m])`, `{host_name="h1", region="eu", service_name="api"} 30`},
		{`sum by (http_route) (count_over_time({service_name="api"}[30m]))`, `{http_route="/checkout"} 30; {http_route="/home"} 150`},
		{`max_over_time({service_name="api"} | json | unwrap duration(latency) [30m]) by (route)`, `{route="/checkout"} 0.09; {route="/home"} 0.1`},
		{`min_over_time({service_name="api"} | json | unwrap duration(latency) [30m]) by (route)`, `{route="/checkout"} 0.01; {route="/home"} 0.01`},
		{`sum_over_time({service_name="api"} | json | status="500" | unwrap status [30m]) by (service_name)`, `{service_name="api"} 15000`},
		{`sum_over_time({service_name="api"} | json | status="500" | keep service_name, status | unwrap status [30m])`, `{service_name="api"} 15000`},
		{`quantile_over_time(0.5, {service_name="api"} | json | unwrap duration(latency) [30m]) by (service_name)`, `{service_name="api"} 0.055`},
		{`avg_over_time({service_name="web"} | logfmt | unwrap bytes(size) [30m]) by (service_name)`, `{service_name="web"} 3000`},
		{`last_over_time({service_name="web"} | logfmt | unwrap duration(took) [30m]) by (service_name)`, `{service_name="web"} 0.3`},
		{`stddev_over_time({service_name="api"} | json | unwrap status [30m]) by (service_name)`, `{service_name="api"} 111.80339887499`},
		{`sum(rate({service_name="api"} |= "error" [10m])) / sum(rate({service_name="api"}[10m]))`, `{} 0.16666666666667`},
		{`topk(1, sum by (service_name) (count_over_time({region=~".+"}[30m])))`, `{service_name="api"} 180`},
		{`absent_over_time({service_name="cron"}[5m])`, `{service_name="cron"} 1`},
		{`absent_over_time({service_name="api"}[5m])`, ``},
		{`label_replace(sum by (service_name) (count_over_time({service_name="web"}[30m])), "svc", "$1", "service_name", "(.*)")`, `{service_name="web", svc="web"} 90`},
		{`sum(count_over_time({service_name="api"} | json | __error__="" [30m]))`, `{} 180`},
	} {
		got := runMetric(t, projectId, tc.query, at, at, 0)
		var parts []string
		for _, s := range got {
			parts = append(parts, fmt.Sprintf("%s %.14g", s.Metric, s.Floats[0].F))
		}
		if strings.Join(parts, "; ") != tc.want {
			t.Errorf("%s:\n got %s\nwant %s", tc.query, strings.Join(parts, "; "), tc.want)
		}
	}
}

func TestMetricQueryFailsOnAPipelineError(t *testing.T) {
	projectId, _ := setupLogs(t)
	q, err := Parse(`sum(count_over_time({service_name="web"} | json [5m]))`)
	if err != nil {
		t.Fatal(err)
	}
	err = RunMetric(context.Background(), MetricRequest{ProjectId: projectId, Query: q.Metric, Start: t0.Add(10 * time.Minute), End: t0.Add(10 * time.Minute)}, func(MetricResult) error { return nil })
	if err == nil || !strings.Contains(err.Error(), "JSONParserErr") {
		t.Fatalf("got %v", err)
	}
}

func TestQueriesStopAtTheReadLimit(t *testing.T) {
	projectId, _ := setupLogs(t)
	previous := maxLinesRead
	maxLinesRead = 50
	t.Cleanup(func() { maxLinesRead = previous })
	expr, _ := ParseLogExpr(`{service_name="api"} |~ "nothing matches this"`)
	_, err := RunLogs(context.Background(), LogsRequest{ProjectId: projectId, Expr: expr, Start: t0, End: t0.Add(time.Hour)})
	if err == nil || !strings.Contains(err.Error(), "more than 50 log lines") {
		t.Fatalf("got %v", err)
	}
}

func TestLabelEndpointsSampleTheRange(t *testing.T) {
	projectId, _ := setupLogs(t)
	req := MetadataRequest{ProjectId: projectId, Start: t0, End: t0.Add(time.Hour)}
	names, err := LabelNames(context.Background(), req)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Join(names, ",") != "detected_level,host_name,region,service_name" {
		t.Fatalf("names %v", names)
	}
	web, _ := ParseSelector(`{service_name="web"}`)
	req.Selectors = [][]*labels.Matcher{web}
	values, err := LabelValues(context.Background(), req, "host_name")
	if err != nil || strings.Join(values, ",") != "h2" {
		t.Fatalf("values %v %v", values, err)
	}
	req.Selectors = nil
	series, err := Series(context.Background(), req)
	if err != nil || len(series) != 3 {
		t.Fatalf("series %v %v", series, err)
	}
	fields, err := DetectedFields(context.Background(), req)
	if err != nil {
		t.Fatal(err)
	}
	types := map[string]string{}
	for _, f := range fields {
		types[f.Label] = f.Type
	}
	if types["user_id"] != "int" || types["http_route"] != "string" || types["trace_id"] != "string" {
		t.Fatalf("fields %+v", fields)
	}
	api, _ := ParseSelector(`{service_name="api"}`)
	req.Selectors = [][]*labels.Matcher{api}
	stats, err := EstimateStats(context.Background(), req)
	if err != nil || stats.Entries != testLines || stats.Streams != 1 {
		t.Fatalf("stats %+v %v", stats, err)
	}
}

// Regressions found in review: each once lost lines or let one query take
// unbounded memory.
func TestReviewRegressions(t *testing.T) {
	projectId, _ := setupLogs(t)
	shadow := models.LogRecord{Id: uuid.New(), ProjectId: projectId, Timestamp: t0.Add(time.Minute), ServiceName: "shadow",
		SeverityText: "INFO", Body: "attribute named like the level", ResourceAttributes: map[string]string{"detected.level": "custom"}}
	if err := telemetry.LogRecordRepository.InsertAsync(context.Background(), []models.LogRecord{shadow}); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		query string
		count int
	}{
		// A numeric filter on a value that is no number sets __error__, which the
		// SQL plan once took for a filter that matches nothing.
		{`{service_name="api"} | region > 5 | __error__="LabelFilterErr"`, testLines},
		{`{service_name="api"} | region > 5 | __error__!=""`, testLines},
		// An attribute named detected.level once replaced the computed level.
		{`{service_name="shadow", detected_level="info"}`, 1},
		// Trailing text after a JSON object is not JSON.
		{`{service_name="shadow"} | line_format "{\"a\":1} tail" | json | __error__="JSONParserErr"`, 1},
	} {
		if got := len(runLogs(t, projectId, tc.query, MaxLimit, false).Entries); got != tc.count {
			t.Errorf("%s: got %d entries, want %d", tc.query, got, tc.count)
		}
	}

	for _, tmpl := range []string{
		`{{add 9223372036854775807 1}}`, `{{mul 9223372036854775807 2}}`,
		`{{repeat 1000 (repeat 1000 "x")}}`,
		`{{replace "x" (repeat 1000 "a") (repeat 1000 "x")}}`,
		`{{regexReplaceAll "x" (repeat 1000 "x") (repeat 1000 "a")}}`,
		`{{printf "%[1]*s" 100000 "a"}}`,
		`{{printf "%0100000d" 1}}`,
		`{{$v := repeat 1000 (repeat 40 "x")}}{{print $v $v}}`,
		`{{$v := repeat 1000 (repeat 40 "x")}}{{html $v $v}}`,
		`{{b64enc (repeat 1000 (repeat 50 "x"))}}`,
		`{{printf "%*d" 100000 1}}`,
	} {
		res := runLogs(t, projectId, `{service_name="shadow"} | line_format "`+strings.ReplaceAll(tmpl, `"`, `\"`)+`"`, 1, false)
		if e := res.Entries[0]; e.Parsed.Get(LabelError) != errTemplate || len(e.Line) > maxTemplateOutput {
			t.Errorf("%s: rendered %d bytes with %s", tmpl, len(e.Line), e.Parsed)
		}
	}

	if _, err := Parse(`count_over_time({service_name="api"}[700h] offset 30h)`); err == nil || !strings.Contains(err.Error(), "at most") {
		t.Errorf("a range past MaxRange was accepted: %v", err)
	}

	api, _ := ParseSelector(`{service_name="api"}`)
	web, _ := ParseSelector(`{service_name="web"}`)
	series, err := Series(context.Background(), MetadataRequest{ProjectId: projectId, Selectors: [][]*labels.Matcher{api, web}, Start: t0, End: t0.Add(time.Hour)})
	if err != nil || len(series) != 2 {
		t.Errorf("two match[] selectors: got %v %v, want the api and web streams", series, err)
	}

	previous := maxPoints
	maxPoints = 100
	t.Cleanup(func() { maxPoints = previous })
	q, _ := Parse(`count_over_time({service_name="api"} | json [5m])`)
	err = RunMetric(context.Background(), MetricRequest{ProjectId: projectId, Query: q.Metric, Start: t0, End: t0.Add(30 * time.Minute), Step: 10 * time.Second}, func(MetricResult) error { return nil })
	if err == nil || !strings.Contains(err.Error(), "more than 100 samples") {
		t.Errorf("the sample budget was not applied: %v", err)
	}
}

func TestSQLCountLimitsAndFallback(t *testing.T) {
	id, _ := setupLogs(t)
	q, err := Parse(`sum by (service_name) (count_over_time({service_name=~"api|web"}[30m]))`)
	if err != nil {
		t.Fatal(err)
	}
	lines, series, cells := maxLinesRead, maxSeries, maxCountCells
	defer func() { maxLinesRead, maxSeries, maxCountCells = lines, series, cells }()
	run := func() error {
		return RunMetric(t.Context(), MetricRequest{ProjectId: id, Query: q.Metric, End: t0.Add(30 * time.Minute)}, func(r MetricResult) error {
			if r.Stats.LinesRead != 270 || len(r.Value.(promql.Vector)) != 2 {
				t.Errorf("fallback: %+v", r)
			}
			return nil
		})
	}
	maxLinesRead = 269
	if err := run(); err == nil || !strings.Contains(err.Error(), "269 log lines") {
		t.Fatalf("line budget: %v", err)
	}
	maxLinesRead = 270
	maxSeries = 1
	if err := run(); err == nil || !strings.Contains(err.Error(), "1 series") {
		t.Fatalf("series budget: %v", err)
	}
	maxSeries = 2
	maxCountCells = 1
	if err := run(); err != nil {
		t.Fatal(err)
	}
}

func TestMetricGaps(t *testing.T) {
	id, _ := setupLogs(t)
	// The orphan at 5m isn't JSON, but it is outside both evaluation windows.
	got := runMetric(t, id, `sum(count_over_time({service_name=~"api|unknown_service"} | json [1m]))`, t0.Add(4*time.Minute), t0.Add(6*time.Minute), 2*time.Minute)
	if len(got) != 1 || len(got[0].Floats) != 2 {
		t.Fatalf("got %v", got)
	}
}

func TestDashboardScopeUsesOriginalKeys(t *testing.T) {
	id, _ := setupLogs(t)
	var records []models.LogRecord
	for _, attrs := range []map[string]string{
		{"account.id": "other", "account_id": "one"},
		{"account.id": "one", "account_id": "other"},
		{"account.id": "one"},
		{"account_id": "one"},
	} {
		records = append(records, models.LogRecord{Id: uuid.New(), ProjectId: id, Timestamp: t0, ServiceName: "checkout", ResourceAttributes: attrs})
	}
	records[3].LogAttributes = map[string]string{"account_id": "other"}
	if err := telemetry.LogRecordRepository.InsertAsync(t.Context(), records); err != nil {
		t.Fatal(err)
	}
	q, err := ParseDashboardQuery(`sum(count_over_time({service_name="checkout"}[1m])) + sum(count_over_time({service_name="checkout"} |~ ".*" [1m]))`, time.Minute, time.Hour)
	if err != nil {
		t.Fatal(err)
	}
	req := MetricRequest{ProjectId: id, Query: q, End: t0, TagFilters: map[string]string{"account_id": "one"}}
	if err := RunMetric(t.Context(), req, func(result MetricResult) error {
		v := result.Value.(promql.Vector)
		if len(v) != 1 || v[0].F != 2 {
			t.Fatalf("wanted one exact match per selector: %v", v)
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
}

func TestInstantBeforeEpoch(t *testing.T) {
	id, _ := setupLogs(t)
	at := time.Unix(0, -500000)
	got := runMetric(t, id, `absent_over_time({service_name="api"}[1m])`, at, at, 0)
	if len(got) != 1 || got[0].Floats[0].T != -1 {
		t.Fatalf("submillisecond instant: %v", got)
	}
}

func TestLogResultBudgets(t *testing.T) {
	id, _ := setupLogs(t)
	cells, size, lines := maxCountCells, maxResultBytes, maxLinesRead
	defer func() { maxCountCells, maxResultBytes, maxLinesRead = cells, size, lines }()
	req := MetadataRequest{ProjectId: id, Start: t0, End: t0.Add(time.Hour)}
	maxLinesRead = 50
	if stats, err := EstimateStats(t.Context(), req); err == nil || !strings.Contains(err.Error(), "50 log lines") || stats.Entries != 0 {
		t.Fatalf("index stats line budget: %+v, %v", stats, err)
	}
	maxLinesRead = lines
	maxCountCells = 1
	if _, err := EstimateStats(t.Context(), req); err == nil || !strings.Contains(err.Error(), "service groups") {
		t.Fatalf("index stats reported partial data: %v", err)
	}
	maxResultBytes = 4096
	if _, err := LabelNames(t.Context(), req); err == nil || !strings.Contains(err.Error(), "response budget") {
		t.Fatalf("metadata budget: %v", err)
	}
	for _, stage := range []string{`line_format "{{repeat 1000 \"<\"}}"`, `label_format key="{{repeat 1000 \"<\"}}"`} {
		expr, err := ParseLogExpr(`{service_name="api"} | ` + stage)
		if err != nil {
			t.Fatal(err)
		}
		res, err := RunLogs(t.Context(), LogsRequest{ProjectId: id, Expr: expr, Start: t0, End: req.End, Limit: 1})
		if res != nil || err == nil || !strings.Contains(err.Error(), "response budget") {
			t.Errorf("%s: %v", stage, err)
		}
	}
}

func TestWideBodySearch(t *testing.T) {
	id, _ := setupLogs(t)
	end := t0.Add(48 * time.Hour)
	for _, search := range []string{
		`{service_name=~".+"} |= "error"`,
		`{detected_level=~".+"} |= "error"`,
		`{service_name=~".+", region!="us"} |= "error"`,
		`{service_name=~".+"} | json | status="500"`,
		`{service_name=~".+"} | logfmt | duration > 100ms`,
		`{service_name=~".+"} | label_format text="{{ __line__ }}" | text=~".*error.*"`,
	} {
		expr, err := ParseLogExpr(search)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := RunLogs(t.Context(), LogsRequest{ProjectId: id, Expr: expr, Start: t0, End: end}); err == nil || !strings.Contains(err.Error(), "24 hours") {
			t.Errorf("%s: %v", search, err)
		}
		q, err := Parse("sum(count_over_time(" + search + "[48h]))")
		if err != nil {
			t.Fatal(err)
		}
		err = RunMetric(t.Context(), MetricRequest{ProjectId: id, Query: q.Metric, End: end}, func(MetricResult) error { return nil })
		if err == nil || !strings.Contains(err.Error(), "24 hours") {
			t.Errorf("metric %s: %v", search, err)
		}
	}
	q, err := Parse(`sum_over_time({service_name=~".+"} | json | unwrap latency | __error__="" [48h])`)
	if err != nil {
		t.Fatal(err)
	}
	err = RunMetric(t.Context(), MetricRequest{ProjectId: id, Query: q.Metric, End: end}, func(MetricResult) error { return nil })
	if err == nil || !strings.Contains(err.Error(), "24 hours") {
		t.Errorf("post-unwrap: %v", err)
	}

	for _, selector := range []string{
		`{service_name="api"} |= "error"`,
		`{detected_level="error"} |= "error"`,
		`{region="eu"} |= "error"`,
		`{service_name=~".+"} | json`,
		`{service_name="api"} | json | status!="500"`,
		`{service_name=~".+"} | label_format svc=service_name | svc="api"`,
	} {
		expr, err := ParseLogExpr(selector)
		if err != nil {
			t.Fatal(err)
		}
		res, err := RunLogs(t.Context(), LogsRequest{ProjectId: id, Expr: expr, Start: t0, End: end})
		if err != nil || len(res.Entries) == 0 {
			t.Errorf("%s: %v", selector, err)
		}
	}
}

func TestMetricLabelBudget(t *testing.T) {
	id, _ := setupLogs(t)
	size := maxResultBytes
	defer func() { maxResultBytes = size }()
	maxResultBytes = 36
	// Two SQL rows cost more than the temporary group budget. Streaming
	// keeps just the two compact service labels.
	q := `sum by (service_name) (count_over_time({service_name=~"api|web"}[30m]))`
	at := t0.Add(30 * time.Minute)
	if len(runMetric(t, id, q, at, at, 0)) != 2 {
		t.Fatal("incomplete fallback")
	}
	for _, text := range []string{q + " + " + q, `count_over_time({service_name="api"} | json [30m])`} {
		parsed, err := Parse(text)
		if err != nil {
			t.Fatal(err)
		}
		err = RunMetric(t.Context(), MetricRequest{ProjectId: id, Query: parsed.Metric, End: at}, func(MetricResult) error { return nil })
		if err == nil || !strings.Contains(err.Error(), "metric labels") {
			t.Fatalf("%s: %v", text, err)
		}
	}
}
