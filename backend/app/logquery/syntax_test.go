package logquery

import (
	"strings"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func TestParseLogQueries(t *testing.T) {
	for _, q := range []string{
		`{service_name="api"}`,
		`{service_name="api", detected_level=~"error|warn"} |= "timeout" != "retry"`,
		`{service_name="api"} |~ "(?i)fail" or "panic" !~ "health"`,
		`{service_name="api"} |> "<_> GET <path> <_>"`,
		`{service_name="api"} | json | status >= 500 and method="GET"`,
		`{service_name="api"} | json status="response.status", ua="headers[\"User-Agent\"]"`,
		`{service_name="api"} | logfmt --strict --keep-empty | duration > 1.5s or size >= 10KB`,
		`{service_name="api"} | logfmt level, msg="message"`,
		`{service_name="api"} | regexp "(?P<method>\\w+) (?P<path>\\S+)"`,
		`{service_name="api"} | pattern "<ip> - <_> \"<method> <path>\""`,
		"{service_name=\"api\"} | line_format `{{.service_name | ToUpper}}: {{__line__}}`",
		`{service_name="api"} | label_format svc=service_name, msg="{{.detected_level}}"`,
		`{service_name="api"} | drop trace_id, span_id, __error__="JSONParserErr"`,
		`{service_name="api"} | keep service_name, detected_level`,
		`{service_name="api"} | decolorize | unpack`,
		`{service_name="api"} | json | (status = 500 or status = 502) , method != "HEAD"`,
		`{service_name="api"} | json | status > -1`,
		`({service_name="api"} |= "x")`,
		`{service_name="api"} # a comment`,
		`{"service_name"="api"}`,
	} {
		if _, err := ParseLogExpr(q); err != nil {
			t.Errorf("%s: %v", q, err)
		}
		parsed, err := Parse(q)
		if err != nil || parsed.Log == nil {
			t.Errorf("%s: not a log query: %v", q, err)
		}
	}
}

func TestParseMetricQueries(t *testing.T) {
	for _, tc := range []struct {
		query string
		aggs  int
	}{
		{`count_over_time({service_name="api"}[5m])`, 1},
		{`sum by (detected_level) (count_over_time({service_name="api"} | drop __error__ [1m]))`, 1},
		{`sum(rate({service_name="api"} |= "error" [5m])) / sum(rate({service_name="api"}[5m]))`, 2},
		{`quantile_over_time(0.99, {service_name="api"} | json | unwrap duration(latency) | __error__="" [5m]) by (route)`, 1},
		{`topk(5, sum by (route) (bytes_rate({service_name="api"}[1h] offset 1h)))`, 1},
		{`avg_over_time({service_name="api"} | logfmt | unwrap bytes(size) [10m])`, 1},
		{`absent_over_time({service_name="cron"}[10m])`, 1},
		{`count_over_time(({service_name="api"} | json)[5m])`, 1},
		{`label_replace(count_over_time({service_name="api"}[5m]), "svc", "$1", "service_name", "(.*)")`, 1},
		{`vector(1)+vector(1)`, 0},
		{`sum(count_over_time({service_name="api"}[5m])) > bool 10`, 1},
	} {
		q, err := Parse(tc.query)
		if err != nil {
			t.Errorf("%s: %v", tc.query, err)
			continue
		}
		if q.Metric == nil || len(q.Metric.Aggs) != tc.aggs {
			t.Errorf("%s: got %+v", tc.query, q)
		}
	}
}

func TestParseRangeAggregation(t *testing.T) {
	q, err := Parse(`quantile_over_time(0.95, {service_name="api"} | json | unwrap duration_seconds(took) [5m] offset 10m) by (route)`)
	if err != nil {
		t.Fatal(err)
	}
	agg := q.Metric.Aggs[0]
	if agg.Func != "quantile_over_time" || agg.Param != 0.95 || agg.Range != 5*time.Minute || agg.Offset != 10*time.Minute {
		t.Fatalf("%+v", agg)
	}
	if agg.Expr.Unwrap == nil || agg.Expr.Unwrap.Label != "took" || agg.Expr.Unwrap.Conv != "duration" {
		t.Fatalf("%+v", agg.Expr.Unwrap)
	}
	if agg.Grouping == nil || agg.Grouping.Without || agg.Grouping.Labels[0] != "route" {
		t.Fatalf("%+v", agg.Grouping)
	}
	if got := q.Metric.Expr.String(); got != "__logql_0__" {
		t.Fatalf("rewritten as %s", got)
	}
}

func TestParseRejects(t *testing.T) {
	for _, tc := range []struct{ query, want string }{
		{`{}`, "at least one label matcher"},
		{`{service_name=~".*"}`, "empty-compatible"},
		{`{service_name="api"} | unwrap latency`, "only be used inside a range aggregation"},
		{`count_over_time({service_name="api"} | json | unwrap x [5m])`, "cannot take an unwrapped value"},
		{`sum_over_time({service_name="api"}[5m])`, "needs an unwrapped value"},
		{`count_over_time({service_name="api"}[5m]) by (x)`, "grouping is only allowed"},
		{`rate_counter({service_name="api"} | unwrap x [5m])`, "not supported"},
		{`sum(http_requests_total)`, "is not a LogQL expression"},
		{`rate(http_requests_total[5m])`, `expected "{"`},
		{`deriv(sum(count_over_time({service_name="api"}[1m]))[1h:5m])`, "subqueries"},
		{`{service_name="api"} + 1`, "unexpected"},
		{`sum(count_over_time({service_name="api"}[5m])) + {service_name="web"}`, "stream selector can only appear"},
		{`{service_name="api"} |= ip("10.0.0.1")`, "ip() line filter is not supported"},
		{`{service_name="api"} | regexp "(\\w+)"`, "no named capture group"},
		{`{service_name="api"} | pattern "<a><b>"`, "separated by literal text"},
		{`{service_name="api"} | status > "x"`, "compares numbers"},
		{`count_over_time({service_name="api"}[$__auto])`, "variable the client should have replaced"},
		{`quantile_over_time(2, {service_name="api"} | unwrap x [5m])`, "between 0 and 1"},
		{strings.Repeat(" ", MaxQueryLength+1), "at most"},
	} {
		_, err := Parse(tc.query)
		if err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("%s: got %v, want an error containing %q", tc.query, err, tc.want)
		}
	}
}

func TestPlanPushesWhatSQLCanApply(t *testing.T) {
	for _, tc := range []struct {
		query    string
		conds    int
		contains []string
		excludes []string
		exact    bool
	}{
		{`{service_name="api"}`, 1, nil, nil, true},
		{`{service_name=~"api|web", detected_level!="debug"} |= "x" != "y" or "z"`, 2, []string{"x"}, []string{"y", "z"}, true},
		{`{service_name=~"a\\.b|c-d"}`, 1, nil, nil, true},
		{`{service_name=~"api.*"}`, 0, nil, nil, false},
		{`{service_name="api", host_name="a"}`, 1, nil, nil, false},
		{`{service_name="api", region="eu"} | detected_level="error" | __error__=""`, 3, nil, nil, true},
		{`{service_name="api"} |~ "x" |= "y"`, 1, []string{"y"}, nil, false},
		{`{service_name="api"} | json | status="500" |= "y"`, 1, []string{"y"}, nil, false},
		{`{service_name="api"} | line_format "{{.x}}" |= "y"`, 1, nil, nil, false},
		{`{service_name="api"} | drop __error__ |= "y"`, 1, []string{"y"}, nil, true},
		{`{service_name="api"} | json | detected_level="error"`, 1, nil, nil, false},
	} {
		expr, err := ParseLogExpr(tc.query)
		if err != nil {
			t.Fatalf("%s: %v", tc.query, err)
		}
		p := planFor(expr)
		if len(p.conditions) != tc.conds || strings.Join(p.lineContains, ",") != strings.Join(tc.contains, ",") ||
			strings.Join(p.lineExcludes, ",") != strings.Join(tc.excludes, ",") || p.exact != tc.exact {
			t.Errorf("%s: got %+v", tc.query, p)
		}
	}
}

func TestInvalidDashboardQueries(t *testing.T) {
	for _, q := range []string{
		`sum(count_over_time({service_name="$service"}[$__auto]))`,
		`count_over_time({service_name="api"} |= "${needle}" [5m])`,
		`count_over_time({service_name="api"} |= "text" or "$needle" [5m])`,
		`count_over_time({service_name="api"} | status="[[code]]" [5m])`,
		`sum_over_time({service_name="api"} | unwrap size | status="$code" [5m])`,
		`"text"`,
		`__logql_0__`,
		`count_over_time({service_name="api"}[200y] offset 200y)`,
		`count_over_time({service_name="api"} | line_format "{{range 10}}{{end}}" [5m])`,
	} {
		if _, err := ParseDashboardQuery(q, time.Minute, time.Hour); err == nil {
			t.Errorf("accepted %s", q)
		}
	}
}

func TestParserLabels(t *testing.T) {
	for _, parser := range []string{"json", "unpack"} {
		expr, err := ParseLogExpr(`{service_name="app"} | ` + parser)
		if err != nil {
			t.Fatal(err)
		}
		l := recordLabels(&models.LogRecord{ResourceAttributes: map[string]string{"status": "original", "status_extracted": "stored", "__error__": "data"}})
		expr.process(time.Time{}, `{"status":"parsed","a.b":"first","a_b":"second","__error_details__":"text"}`, l)
		if l.hasErr() || l.has(LabelErrorDetails) || l.get("status_extracted") != "stored" || l.get("status_extracted_extracted") != "parsed" || l.get("a_b") != "second" {
			t.Errorf("%s: %v", parser, l.m)
		}
	}
	pairs, err := parseLogfmt("a=1\tb=\"bad\\q\" c=3", true)
	if err == nil || len(pairs) != 1 {
		t.Errorf("strict: %v %v", pairs, err)
	}
	pairs, err = parseLogfmt("a=1\tb=\"bad\\q\" c=3", false)
	if err != nil || len(pairs) != 2 || pairs[1].key != "c" {
		t.Errorf("lenient: %v %v", pairs, err)
	}
}

func TestPipelineEdgeCases(t *testing.T) {
	expr, err := ParseLogExpr(`{service_name="api"} | json duration="headers[\"x]y\"]" | duration > 1µs | label_format dst=duration, duration=missing`)
	if err != nil {
		t.Fatal(err)
	}
	l := recordLabels(&models.LogRecord{ServiceName: "api"})
	_, keep := expr.process(time.Time{}, `{"headers":{"x]y":"2µs"}}`, l)
	if !keep || l.get("dst") != "2µs" || l.has("duration") {
		t.Fatal(l.m)
	}
}

func TestRegexReplacementLimit(t *testing.T) {
	replace := boundedRegex(false)
	got, err := replace("(x)x+", strings.Repeat("x", 1000), strings.Repeat("$1", 100))
	if err != nil || got != strings.Repeat("x", 100) {
		t.Fatalf("short capture: %q, %v", got, err)
	}
	if _, err := replace("(x+)", strings.Repeat("x", 1000), strings.Repeat("$1", 100)); err == nil {
		t.Fatal("oversized capture expansion succeeded")
	}
	got, err = replace("(?P<key>x)", "a x b", "$$${key}-$0")
	if err != nil || got != "a $x-x b" {
		t.Fatalf("escaped dollar: %q, %v", got, err)
	}
}

func TestDashboardCaptureReferences(t *testing.T) {
	q := `label_replace(count_over_time({service_name="api"} | line_format "{{$msg := __line__}}{{$msg}}" |= "$1" [5m]), "svc", "${service}", "service_name", "(?P<service>.*)")`
	if _, err := ParseDashboardQuery(q, time.Minute, time.Hour); err != nil {
		t.Fatal(err)
	}
}

func TestPrintfStringPrecision(t *testing.T) {
	s := strings.Repeat("x", 40000)
	got, err := boundedPrintf("%%%.1s%.1s%.1s", s, s, "語")
	if err != nil || got != "%xx語" {
		t.Fatalf("short output: %q, %v", got, err)
	}
	if _, err := boundedPrintf("%s%s", s, s); err == nil {
		t.Fatal("accepted oversized output")
	}
}

func TestTemplateWorkBounds(t *testing.T) {
	large := strings.Repeat("語", maxTemplateOutput+1)
	if align(2, large+"a", true) != "語a" || align(2, "a"+large, false) != "a語" || align(3, "語", true) != "  語" || align(3, "語", false) != "語  " {
		t.Fatal("alignment changed")
	}
	if _, err := boundedRegex(true)("語", large, ""); err != errTooManyMatches {
		t.Fatalf("expected match limit, got %v", err)
	}
	f := newTemplateFuncs()
	tmpl, err := f.parse(`{{count "語" (__line__)}}`)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.render(tmpl, large, time.Time{}, nil); err == nil {
		t.Fatal("expected count to reject too many matches")
	}
}
