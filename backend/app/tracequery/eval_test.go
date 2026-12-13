package tracequery

import (
	"slices"
	"strings"
	"testing"

	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
)

// A request: the api's server span calls the db twice and a cache once; the
// second query fails, and the worker picks up a job the request queued.
//
//	0 GET /orders (api, server)
//	├── 1 SELECT (api, client, 30ms)
//	├── 2 SELECT (api, client, 120ms, error, exception event)
//	│   └── 3 pool.acquire (api, internal)
//	├── 4 cache.get (api, client, http.status_code 200)
//	└── 5 process (worker, consumer, http.status_code 500, tags ["a","b"])
func requestTrace() *Trace {
	arr := &commonpb.KeyValue{Key: "tags", Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_ArrayValue{ArrayValue: &commonpb.ArrayValue{
		Values: []*commonpb.AnyValue{{Value: &commonpb.AnyValue_StringValue{StringValue: "a"}}, {Value: &commonpb.AnyValue_StringValue{StringValue: "b"}}}}}}}
	return memoryTrace(0, []testSpan{
		{name: "GET /orders", service: "api", parent: -1, durMs: 300, kind: tracepb.Span_SPAN_KIND_SERVER, attrs: []*commonpb.KeyValue{str("http.route", "/orders")}, resource: []*commonpb.KeyValue{str("env", "prod")}},
		{name: "SELECT", service: "api", parent: 0, startMs: 10, durMs: 30, kind: tracepb.Span_SPAN_KIND_CLIENT, attrs: []*commonpb.KeyValue{str("db.system", "postgresql")}},
		{name: "SELECT", service: "api", parent: 0, startMs: 50, durMs: 120, kind: tracepb.Span_SPAN_KIND_CLIENT, status: tracepb.Status_STATUS_CODE_ERROR,
			attrs:  []*commonpb.KeyValue{str("db.system", "postgresql")},
			events: []*tracepb.Span_Event{{Name: "exception", TimeUnixNano: 1_700_000_000_000_000_000 + 100e6, Attributes: []*commonpb.KeyValue{str("exception.message", "deadlock detected")}}}},
		{name: "pool.acquire", service: "api", parent: 2, startMs: 51, durMs: 5, kind: tracepb.Span_SPAN_KIND_INTERNAL},
		{name: "cache.get", service: "api", parent: 0, startMs: 200, durMs: 2, kind: tracepb.Span_SPAN_KIND_CLIENT, attrs: []*commonpb.KeyValue{num("http.status_code", 200)}},
		{name: "process", service: "worker", parent: 0, startMs: 250, durMs: 40, kind: tracepb.Span_SPAN_KIND_CONSUMER, attrs: []*commonpb.KeyValue{num("http.status_code", 500), arr}},
	})
}

func matchNames(t *testing.T, tr *Trace, query string) string {
	t.Helper()
	q, err := Parse(query)
	if err != nil {
		t.Fatalf("Parse(%q): %v", query, err)
	}
	var sets []string
	for _, set := range q.Pipeline.eval([]Spanset{{Spans: tr.Spans}}) {
		var names []string
		for _, s := range set.Spans {
			names = append(names, s.S.GetName())
		}
		prefix := ""
		for _, g := range set.Groups {
			prefix += g.Text + "=" + g.Value.Text() + ":"
		}
		sets = append(sets, prefix+strings.Join(names, ","))
	}
	return strings.Join(sets, " | ")
}

func TestEvaluate(t *testing.T) {
	tr := requestTrace()
	for query, want := range map[string]string{
		`{ }`:                 "GET /orders,SELECT,SELECT,pool.acquire,cache.get,process",
		`{ name = "SELECT" }`: "SELECT,SELECT",
		`{ name != "SELECT" && resource.service.name = "api" }`: "GET /orders,pool.acquire,cache.get",
		`{ status = error }`:                                                         "SELECT",
		`{ status != error && kind = client }`:                                       "SELECT,cache.get",
		`{ duration >= 100ms }`:                                                      "GET /orders,SELECT",
		`{ span:duration < 5ms }`:                                                    "cache.get",
		`{ .http.status_code >= 500 }`:                                               "process",
		`{ span.http.status_code = 200 }`:                                            "cache.get",
		`{ span.http.status_code = "200" }`:                                          "",
		`{ .http.status_code > 100.5 }`:                                              "cache.get,process",
		`{ .env = "prod" && kind = server }`:                                         "GET /orders",
		`{ resource.env = "prod" && span.env = "prod" }`:                             "",
		`{ .db.system = nil && .http.status_code != nil }`:                           "cache.get,process",
		`{ name =~ "SEL.*" }`:                                                        "SELECT,SELECT",
		`{ name =~ "SEL" }`:                                                          "",
		`{ name !~ "S.*|p.*" }`:                                                      "GET /orders,cache.get",
		`{ event.exception.message =~ ".*deadlock.*" }`:                              "SELECT",
		`{ event:name = "exception" && event:timeSinceStart = 50ms }`:                "SELECT",
		`{ span.tags = "b" }`:                                                        "process",
		`{ span.tags != "c" }`:                                                       "process",
		`{ rootName = "GET /orders" && rootServiceName = "api" && kind = consumer }`: "process",
		`{ traceDuration > 250ms && span:childCount = 4 }`:                           "GET /orders",
		`{ trace:id = "00000000000000000000000000000001" && span:parentID = "" }`:    "GET /orders",
		`{ .http.status_code * 2 = 1000 }`:                                           "process",
		`{ duration * 2 > 200ms && duration - 20ms < 110ms }`:                        "SELECT",
		`{ !(kind = client) && name != "GET /orders" }`:                              "pool.acquire,process",
		`{ nestedSetLeft = 1 && nestedSetRight = 12 && nestedSetParent = -1 }`:       "GET /orders",
		`{ nestedSetParent = 4 && nestedSetLeft = 5 && nestedSetRight = 6 }`:         "pool.acquire",
		`{ instrumentation:name = "test" && kind = internal }`:                       "pool.acquire",

		`{ kind = server } > { kind = client }`:         "SELECT,SELECT,cache.get",
		`{ kind = server } >> { kind = internal }`:      "pool.acquire",
		`{ kind = server } > { kind = internal }`:       "",
		`{ status = error } < { name = "GET /orders" }`: "GET /orders",
		`{ status = error } < { name = "SELECT" }`:      "",
		`{ name = "pool.acquire" } < { }`:               "SELECT",
		`{ name = "pool.acquire" } << { }`:              "GET /orders,SELECT",
		`{ status = error } ~ { kind = client }`:        "SELECT,cache.get",
		`{ kind = server } !> { }`:                      "GET /orders,pool.acquire",
		`{ name = "GET /orders" } !>> { }`:              "GET /orders",
		`{ kind = server } &> { status = error }`:       "GET /orders,SELECT",
		`{ kind = server } &>> { kind = internal }`:     "GET /orders,pool.acquire",
		`{ status = error } && { name = "process" }`:    "SELECT,process",
		`{ status = error } && { name = "missing" }`:    "",
		`{ status = error } || { name = "process" }`:    "SELECT,process",

		`{ } | count() > 5`:                                        "GET /orders,SELECT,SELECT,pool.acquire,cache.get,process",
		`{ } | count() > 6`:                                        "",
		`{ kind = client } | avg(duration) > 50ms`:                 "SELECT,SELECT,cache.get",
		`{ kind = client } | max(duration) = 120ms`:                "SELECT,SELECT,cache.get",
		`{ kind = client } | sum(duration) > 200ms`:                "",
		`{ } | by(resource.service.name)`:                          "by(resource.service.name)=api:GET /orders,SELECT,SELECT,pool.acquire,cache.get | by(resource.service.name)=worker:process",
		`{ } | by(resource.service.name) | count() = 1`:            "by(resource.service.name)=worker:process",
		`{ } | by(kind) | { status = error }`:                      "by(kind)=client:SELECT",
		`{ } | by(kind) | coalesce()`:                              "GET /orders,SELECT,SELECT,pool.acquire,cache.get,process",
		`({ kind = client } | count() > 2) && { kind = consumer }`: "SELECT,SELECT,cache.get,process",
	} {
		if got := matchNames(t, tr, query); got != want {
			t.Errorf("%s\n got: %s\nwant: %s", query, got, want)
		}
	}
}

func TestCompareArraysAndTypes(t *testing.T) {
	arr := Value{K: KindArray, Arr: []Value{Int(1), Int(5)}}
	cases := []struct {
		op   string
		l, r Value
		want bool
	}{
		{"=", arr, Int(5), true},
		{"!=", arr, Int(5), false},
		{">", arr, Int(4), true},
		{"<", arr, Int(1), false},
		{"=", Int(3), Float(3), true},
		{"=", String("3"), Int(3), false},
		{"!=", String("3"), Int(3), false},
		{"=", Bool(true), Bool(true), true},
		{"<", Bool(false), Bool(true), false},
		{"=", Duration(1e9), Int(1e9), true},
		{"=", nilValue, nilValue, false},
	}
	for _, c := range cases {
		if got := compare(c.op, c.l, c.r, nil); got != c.want {
			t.Errorf("compare(%s, %v, %v) = %v", c.op, c.l, c.r, got)
		}
	}
}

func TestStructuralOnDeepTrace(t *testing.T) {
	const depth = 20_000
	spans := make([]testSpan, depth)
	for i := range spans {
		spans[i] = testSpan{name: "n", service: "s", parent: i - 1, startMs: int64(i), durMs: 1}
	}
	spans[0].name = "root"
	spans[depth-1].name = "leaf"
	tr := memoryTrace(1, spans)
	if got := matchNames(t, tr, `{ name = "root" } >> { name = "leaf" }`); got != "leaf" {
		t.Fatalf("got %q", got)
	}
	if got := matchNames(t, tr, `{ name = "leaf" } << { name = "root" }`); got != "root" {
		t.Fatalf("got %q", got)
	}
	if got := matchNames(t, tr, `{ } >> { name = "leaf" }`); got != "leaf" {
		t.Fatalf("got %q", got)
	}
}

func TestParentCycleIsCut(t *testing.T) {
	tr := memoryTrace(2, []testSpan{{name: "a", service: "s", parent: 1}, {name: "b", service: "s", parent: 0}})
	got := matchNames(t, tr, `{ } >> { }`)
	if got != "a" && got != "b" {
		t.Fatalf("a cycle must be cut once, got %q", got)
	}
}

func TestQuantileAndHistogram(t *testing.T) {
	if got := quantile([]float64{4, 1, 3, 2}, 0.5); got != 2.5 {
		t.Fatalf("median = %v", got)
	}
	if got := histogramBucket(0.3); got != 0.5 {
		t.Fatalf("bucket = %v", got)
	}
	if got := histogramBucket(1); got != 1 {
		t.Fatalf("bucket = %v", got)
	}
}

func TestTagSearch(t *testing.T) {
	text, err := FromTagSearch(`service.name=api http.status_code="500" status=error`, 0, 0)
	if err != nil {
		t.Fatal(err)
	}
	q, err := Parse(text)
	if err != nil {
		t.Fatalf("%s: %v", text, err)
	}
	if !slices.Contains([]string{`{ ."service.name" = "api" && ."http.status_code" = "500" && status = error }`}, text) {
		t.Fatalf("query %s", text)
	}
	_ = q
	if _, err := FromTagSearch(`status=broken`, 0, 0); err == nil {
		t.Fatal("an unknown status was accepted")
	}
}
