package tracequery

import (
	"math"
	"strconv"
	"strings"
	"testing"
	"time"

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
	for _, set := range q.Pipeline.eval(t.Context(), []Spanset{{Spans: tr.Spans}}) {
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
		`{ status = error }`:                                          "SELECT",
		`{ status != error && kind = client }`:                        "SELECT,cache.get",
		`{ duration >= 100ms }`:                                       "GET /orders,SELECT",
		`{ span:duration < 5ms }`:                                     "cache.get",
		`{ .http.status_code >= 500 }`:                                "process",
		`{ span.http.status_code = 200 }`:                             "cache.get",
		`{ span.http.status_code = "200" }`:                           "",
		`{ .http.status_code > 100.5 }`:                               "cache.get,process",
		`{ .env = "prod" && kind = server }`:                          "GET /orders",
		`{ resource.env = "prod" && span.env = "prod" }`:              "",
		`{ .db.system = nil && .http.status_code != nil }`:            "cache.get,process",
		`{ name =~ "SEL.*" }`:                                         "SELECT,SELECT",
		`{ name =~ "SEL" }`:                                           "",
		`{ name !~ "S.*|p.*" }`:                                       "GET /orders,cache.get",
		`{ event.exception.message =~ ".*deadlock.*" }`:               "SELECT",
		`{ event:name = "exception" && event:timeSinceStart = 50ms }`: "SELECT",
		`{ span.tags = "b" }`:                                         "process",
		`{ span.tags != "c" }`:                                        "process",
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
		`{ name = "pool.acquire" } &< { }`:              "SELECT,pool.acquire",
		`{ name = "cache.get" } &~ { kind = consumer }`: "cache.get,process",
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
	spans[depth-2].name = "near"
	tr := memoryTrace(1, spans)
	if got := matchNames(t, tr, `{} &<< { name = "near" }`); got != "near,leaf" {
		t.Fatalf("got %q", got)
	}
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
	tr := memoryTrace(0, []testSpan{
		{name: "integer", service: "api", status: tracepb.Status_STATUS_CODE_ERROR, attrs: []*commonpb.KeyValue{num("http.status_code", 500)}},
		{name: "string", service: "api", status: tracepb.Status_STATUS_CODE_ERROR, attrs: []*commonpb.KeyValue{str("http.status_code", "500")}},
		{name: "other-service", service: "web", status: tracepb.Status_STATUS_CODE_ERROR, attrs: []*commonpb.KeyValue{str("http.status_code", "500")}},
		{name: "other-status", service: "api", attrs: []*commonpb.KeyValue{num("http.status_code", 500)}},
		{name: "unknown", service: "api", attrs: []*commonpb.KeyValue{str("http.status_code", "unknown")}},
	})
	if got := matchNames(t, tr, text); got != "integer,string" {
		t.Fatalf("%s matched %q", text, got)
	}
	text, err = FromTagSearch("http.status_code=unknown", 0, 0)
	if err != nil || matchNames(t, tr, text) != "unknown" {
		t.Fatalf("%s: %v", text, err)
	}
	if _, err := FromTagSearch(`status=broken`, 0, 0); err == nil {
		t.Fatal("an unknown status was accepted")
	}
}

func TestTraceQLValues(t *testing.T) {
	for _, pair := range [][2]Value{{Int(9007199254740993), Float(9007199254740992)}, {Float(1 << 63), Int(math.MaxInt64)}, {Int(-3), Float(-3.5)}} {
		a, b := pair[0], pair[1]
		if compare("=", a, b, nil) || !compare(">", a, b, nil) || !compare("<", b, a, nil) {
			t.Errorf("ordering %v > %v", a, b)
		}
	}
	arr := func(v Value) Value { return Value{K: KindArray, Arr: []Value{v}} }
	if compare("!=", arr(Int(1)), nilValue, nil) {
		t.Error("missing operand matched")
	}
	keys := map[string]bool{}
	for _, v := range []Value{Float(math.NaN()), Float(math.Inf(1)), Int(1), String("NaN"), Float(1)} {
		a := arr(v)
		if keys[a.key()] || a.Text() == "" {
			t.Errorf("array %v: %q", a, a.key())
		}
		keys[a.key()] = true
	}
	group := func(a, b string) string { return labelsKey([]Label{{"span.a", String(a)}, {"span.b", String(b)}}) }
	if group("a", "u,\"span.b\"=bv") == group("a,\"span.b\"=bu", "v") {
		t.Error("label boundary collision")
	}
	display := map[string]bool{}
	for _, v := range []Value{Int(1), Float(1), String("1"), String("#int:1"), nilValue, String("")} {
		key := (Series{Labels: []Label{{"span.a", v}}}).PromLabels().String()
		if display[key] {
			t.Errorf("duplicate widget key %s", key)
		}
		display[key] = true
	}
}

func TestTraceQLGrammarEdges(t *testing.T) {
	tr := memoryTrace(1, []testSpan{{name: "a", parent: -1, attrs: []*commonpb.KeyValue{num("123code", math.MinInt64)}}, {name: "b", parent: 0, startMs: 1}})
	for query, want := range map[string]string{
		"{ .123code = -9223372036854775808 }": "a",
		"{} | count() + 2 * 3 = 8":            "a,b",
		"{} | (count() + 2) * 3 = 12":         "a,b",
		"{} | count() + 2 * 3 = 12":           "",
	} {
		if got := matchNames(t, tr, query); got != want {
			t.Errorf("%s: %q", query, got)
		}
	}
	for _, q := range []string{"{ .v = 9223372036854775808 }", "{ .v = -9223372036854775809 }", "{} | compare({},2,0)", "{} | compare({},2,8,7)", "{} | rate() by (link:spanID)", "{} | rate() by (event:name)", "{} | max_over_time(event.n)", "by(name) | rate()"} {
		if _, err := Parse(q); err == nil {
			t.Errorf("accepted %s", q)
		}
	}
	if _, err := Parse("{} | compare({},2,0,9)"); err != nil {
		t.Fatal(err)
	}
	if _, err := Parse("{name = \"v\" \"100%s\"}"); err == nil || strings.Contains(err.Error(), "%!") {
		t.Errorf("diagnostic: %v", err)
	}
	for _, tags := range []string{"status=server", "kind=true", "status=nil"} {
		if _, err := FromTagSearch(tags, 0, 0); err == nil {
			t.Errorf("accepted %s", tags)
		}
	}
}

func TestCompareOverflowTotals(t *testing.T) {
	q, _ := Parse("{} | compare({}, 1)")
	c := newComparison(q.Metrics, &metricStore{series: map[string]*seriesAcc{}, points: 1, fanout: 1})
	span := requestTrace().Root
	for i := 0; i <= maxCompareValues; i++ {
		span.S.Name = strconv.Itoa(i)
		if err := c.observe(t.Context(), span, 0); err != nil {
			t.Fatal(err)
		}
	}
	key := labelsKey([]Label{{compareTypeLabel, String("selection_total")}, {"span:name", nilValue}})
	if got := c.series()[key].cells[0].count; got != maxCompareValues+1 {
		t.Errorf("total %d", got)
	}
}

func TestRankedExemplars(t *testing.T) {
	series := func(a, b float64) Series {
		return Series{Samples: []Sample{{time.Unix(0, 10), a}, {time.Unix(0, 20), b}}, Exemplars: []Exemplar{{T: time.Unix(0, 8), bucket: 10}, {T: time.Unix(0, 13), bucket: 20}}}
	}
	for op, want := range map[string]float64{"topk": 2, "bottomk": 1} {
		out := applySecondStage(t.Context(), secondStage{op, 1}, []Series{series(1, 2), series(2, 1)})
		if len(out) != 2 {
			t.Fatal(out)
		}
		for _, s := range out {
			if len(s.Samples) != 1 || s.Samples[0].V != want {
				t.Fatalf("%s retained %v, want one sample with value %v", op, s.Samples, want)
			}
			if len(s.Exemplars) != 1 || s.Exemplars[0].bucket != s.Samples[0].T.UnixNano() {
				t.Fatal(s)
			}
		}
		thinExemplars(out, 1)
		if len(out[0].Exemplars)+len(out[1].Exemplars) != 1 {
			t.Fatal("unallocated exemplar")
		}
		thinExemplars(out, 0)
		if len(out[0].Exemplars)+len(out[1].Exemplars) != 0 {
			t.Fatal("zero budget")
		}
	}
}

func TestCompareIndependentAttributeRankings(t *testing.T) {
	q, _ := Parse("{} | compare({}, 1)")
	c := newComparison(q.Metrics, &metricStore{series: map[string]*seriesAcc{}, points: 1, fanout: 1})
	span := requestTrace().Root
	for _, v := range []string{"rare", "common", "common"} {
		span.S.Attributes = []*commonpb.KeyValue{str("a", "x\x00"+String("rare").key()), str("a\x00"+String("x").key(), v)}
		if err := c.observe(t.Context(), span, 0); err != nil {
			t.Fatal(err)
		}
	}
	key := labelsKey([]Label{{compareTypeLabel, String("selection")}, {"span.a\x00" + String("x").key(), String("rare")}})
	if c.series()[key] != nil {
		t.Error("an unrelated attribute let a low-ranked value through")
	}
}

func TestNestedArrayText(t *testing.T) {
	value := Value{K: KindArray, Arr: []Value{String("a"), nilValue, Float(math.Inf(1))}}
	value = Value{K: KindArray, Arr: []Value{value, Int(2)}}
	if got := value.Text(); got != `[["a",null,"+Inf"],2]` {
		t.Fatal(got)
	}
}

func TestSignedFiltersRequireUnambiguousStrings(t *testing.T) {
	bytes := &commonpb.KeyValue{Key: "tenant", Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_BytesValue{BytesValue: []byte("abc")}}}
	tr := memoryTrace(0, []testSpan{
		{name: "bytes", service: "api", attrs: []*commonpb.KeyValue{bytes}},
		{name: "conflict", service: "api", resource: []*commonpb.KeyValue{str("service.name", "worker")}},
		{name: "valid", service: "api", attrs: []*commonpb.KeyValue{str("tenant", "YWJj")}},
	})
	filters := map[string]string{"tenant": "YWJj", "server_name": "api"}
	for _, s := range tr.Spans {
		if s.inScope(filters) != (s.S.Name == "valid") || s.inScope(map[string]string{"server_name": "api"}) != (s.S.Name != "conflict") {
			t.Fatalf("filter mismatch on %s", s.S.Name)
		}
	}
}

func TestFilterBindingsFollowRetainedSpans(t *testing.T) {
	tr := memoryTrace(0, []testSpan{
		{name: "root", parent: -1, events: []*tracepb.Span_Event{{Name: "a"}, {Name: "b"}},
			links: []*tracepb.Span_Link{{Attributes: []*commonpb.KeyValue{str("id", "x")}}, {Attributes: []*commonpb.KeyValue{str("id", "y")}}}},
		{name: "child", parent: 0, events: []*tracepb.Span_Event{{Name: "b"}},
			links: []*tracepb.Span_Link{{Attributes: []*commonpb.KeyValue{str("id", "y")}}}},
	})
	for query, want := range map[string]string{
		`{event:name="a"} &> {event:name="b"} | by(event:name)`:              "by(event:name)=a:root | by(event:name)=b:child",
		`{link.id="x"} &> {link.id="y"} | by(link.id)`:                       "by(link.id)=x:root | by(link.id)=y:child",
		`({event:name="b"} | count() > 2) || {name="root"} | by(event:name)`: "by(event:name)=nil:root",
		`{event:name=~".*"} | by(event:name)`:                                "by(event:name)=a:root | by(event:name)=b:child",
		`{event:name="a"} || {event:name="b"}`:                               "root,child",
		`{event:name="a"} && {link.id="x"} | by(event:name) | by(link.id)`:   "by(event:name)=a:by(link.id)=x:root",
		`{event:name="a"} | {link.id="y"} | by(event:name)`:                  "by(event:name)=a:root",
	} {
		if got := matchNames(t, tr, query); got != want {
			t.Errorf("%s: got %q, want %q", query, got, want)
		}
	}
}

func TestDuplicateResourceServiceUsesIngestedName(t *testing.T) {
	tr := memoryTrace(0, []testSpan{{name: "root", parent: -1, service: "api", resource: []*commonpb.KeyValue{str("service.name", "worker")}}})
	if got := matchNames(t, tr, `{resource.service.name="api" && rootServiceName="api"}`); got != "root" {
		t.Errorf("duplicate service name: got %q", got)
	}
}

func TestBooleanOperatorPrecedence(t *testing.T) {
	tr := memoryTrace(0, []testSpan{{name: "a", parent: -1}})
	for q, want := range map[string]string{
		`{ name = "a" || span.b = 1 && span.c = 1 }`:           "",
		`{ name = "a" || (span.b = 1 && span.c = 1) }`:         "a",
		`{ name = "a" } || { span.b = 1 } && { span.c = 1 }`:   "",
		`{ name = "a" } || ({ span.b = 1 } && { span.c = 1 })`: "a",
	} {
		if got := matchNames(t, tr, q); got != want {
			t.Errorf("%s: got %q, want %q", q, got, want)
		}
	}
}

func TestEmptyArrayNegation(t *testing.T) {
	empty := &commonpb.KeyValue{Key: "tags", Value: Value{K: KindArray}.Proto()}
	tr := memoryTrace(0, []testSpan{{name: "empty", parent: -1, attrs: []*commonpb.KeyValue{empty}}, {name: "missing", parent: 0}})
	for _, q := range []string{`{ span.tags != "a" }`, `{ span.tags !~ "a" }`} {
		if got := matchNames(t, tr, q); got != "empty" {
			t.Errorf("%s: got %q", q, got)
		}
	}
}

func TestScalarAverageDoesNotOverflow(t *testing.T) {
	attr := &commonpb.KeyValue{Key: "v", Value: Float(1e308).Proto()}
	tr := memoryTrace(0, []testSpan{
		{name: "a", parent: -1, attrs: []*commonpb.KeyValue{attr}},
		{name: "b", parent: 0, attrs: []*commonpb.KeyValue{attr}},
	})
	if got := matchNames(t, tr, "{} | avg(span.v) = 1e308"); got != "a,b" {
		t.Errorf("average of two equal finite values: %q", got)
	}
}

func TestScalarSums(t *testing.T) {
	tr := memoryTrace(0, []testSpan{
		{name: "a", parent: -1, attrs: []*commonpb.KeyValue{num("offset", 9007199254740993), num("over", math.MaxInt64), num("mixed", 1), num("n", 1)}},
		{name: "b", parent: 0, attrs: []*commonpb.KeyValue{num("over", 1), {Key: "mixed", Value: Float(0.5).Proto()}, num("n", 2)}},
	})
	for q, want := range map[string]string{
		"{} | sum(span.offset) = 9007199254740993": "a,b",
		"{} | sum(span.offset) = 9007199254740992": "",
		"{} | sum(span.over) != 0":                 "",
		"{} | sum(span.mixed) = 1.5":               "a,b",
		"{} | avg(span.n) = 1.5":                   "a,b",
	} {
		if got := matchNames(t, tr, q); got != want {
			t.Errorf("%s: got %q, want %q", q, got, want)
		}
	}
}

func TestTempoDurations(t *testing.T) {
	for literal, want := range map[string]time.Duration{
		"1d":        24 * time.Hour,
		"1w":        7 * 24 * time.Hour,
		"1y":        365 * 24 * time.Hour,
		"1w1d1h30m": 193*time.Hour + 30*time.Minute,
		"1h30m":     90 * time.Minute,
		"1.5s":      1500 * time.Millisecond,
	} {
		tok, n, err := lexNumber(literal)
		if err != nil || n != len(literal) || tok.kind != tDuration || tok.i != int64(want) {
			t.Errorf("%s: got %+v %v", literal, tok, err)
		}
	}
}

func TestDoubleAnyValue(t *testing.T) {
	for _, test := range []struct {
		f    float64
		want any
	}{{math.Inf(1), "Infinity"}, {math.Inf(-1), "-Infinity"}, {math.NaN(), "NaN"}, {1.25, 1.25}} {
		if got := Float(test.f).AnyValue(); got["doubleValue"] != test.want {
			t.Errorf("%v: got %v", test.f, got)
		}
	}
}
