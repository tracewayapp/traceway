//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package tracequery

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"math"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
)

// t0 is when the first test trace starts; one starts every 30 seconds.
var t0 = time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)

const testTraces = 40

// storeTrace writes a test trace as OTLP ingest stores it.
func storeTrace(t *testing.T, projectId uuid.UUID, trace int, start time.Time, spans []testSpan) {
	t.Helper()
	var rows []models.OtelSpan
	for _, rs := range buildOTLP(trace, uint64(start.UnixNano()), spans) {
		s := rs.ScopeSpans[0].Spans[0]
		context := &tracepb.ResourceSpans{Resource: rs.Resource, ScopeSpans: []*tracepb.ScopeSpans{{Scope: rs.ScopeSpans[0].Scope}}}
		begin := shared.OtelNanosToTime(s.StartTimeUnixNano)
		rows = append(rows, models.OtelSpan{OTLP: s, Context: context, Span: models.Span{
			ProjectId: projectId, TraceId: hex.EncodeToString(s.TraceId), SpanId: hex.EncodeToString(s.SpanId),
			ParentSpanId: hex.EncodeToString(s.ParentSpanId), Name: s.Name, StartTime: begin, RecordedAt: begin,
			Duration: shared.OtelDuration(s.StartTimeUnixNano, s.EndTimeUnixNano), SpanKind: int32(s.Kind),
			StatusCode: int32(s.GetStatus().GetCode()), ServiceName: rs.Resource.Attributes[0].GetValue().GetStringValue(), ScopeName: "test",
		}})
	}
	if _, err := telemetry.OtelSpanRepository.InsertAsync(context.Background(), rows); err != nil {
		t.Fatal(err)
	}
}

// setupTraces stores testTraces requests of the api, every fifth with a failed
// query, and a worker job that runs alone every fourth.
func setupTraces(t *testing.T) uuid.UUID {
	t.Helper()
	dbtest.SetupSQLite(t)
	projectId := uuid.New()
	for i := 0; i < testTraces; i++ {
		status := tracepb.Status_STATUS_CODE_UNSET
		var events []*tracepb.Span_Event
		if i%5 == 0 {
			status = tracepb.Status_STATUS_CODE_ERROR
			events = []*tracepb.Span_Event{{Name: "exception", Attributes: []*commonpb.KeyValue{str("exception.message", "deadlock")}}}
		}
		route := "/orders"
		if i%2 == 1 {
			route = "/users"
		}
		storeTrace(t, projectId, i, t0.Add(time.Duration(i)*30*time.Second), []testSpan{
			{name: "GET " + route, service: "api", parent: -1, durMs: 100 + int64(i), kind: tracepb.Span_SPAN_KIND_SERVER,
				attrs: []*commonpb.KeyValue{str("http.route", route), num("http.status_code", 200+int64(i%5/4)*300)}},
			{name: "SELECT", service: "api", parent: 0, startMs: 10, durMs: 10 * int64(i%10+1), kind: tracepb.Span_SPAN_KIND_CLIENT, status: status,
				attrs: []*commonpb.KeyValue{str("db.system", "postgresql")}, events: events},
		})
		if i%4 == 0 {
			storeTrace(t, projectId, 1000+i, t0.Add(time.Duration(i)*30*time.Second+time.Second), []testSpan{
				{name: "sync", service: "worker", parent: -1, durMs: 50, kind: tracepb.Span_SPAN_KIND_CONSUMER},
			})
		}
	}
	// A span stored twice, as a retried export leaves it: the longer one wins.
	storeTrace(t, projectId, 0, t0, []testSpan{{name: "GET /orders", service: "api", parent: -1, durMs: 1, kind: tracepb.Span_SPAN_KIND_SERVER}})
	// Another project's spans are never read.
	storeTrace(t, uuid.New(), 5000, t0, []testSpan{{name: "GET /orders", service: "api", parent: -1, durMs: 1}})
	return projectId
}

func search(t *testing.T, projectId uuid.UUID, query string, limit int) *SearchResult {
	t.Helper()
	q, err := Parse(query)
	if err != nil {
		t.Fatal(err)
	}
	r, err := Search(context.Background(), SearchRequest{ProjectId: projectId, Query: q, Start: t0.Add(-time.Minute), End: t0.Add(time.Hour), Limit: limit})
	if err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	return r
}

func TestSearchSQLite(t *testing.T) {
	projectId := setupTraces(t)
	for query, want := range map[string]int{
		`{ trace:id = "0000000000000000000000000000000A" }`:     1,
		`{ "00000000-0000-0000-0000-00000000000A" = trace:id }`: 1,
		`{ trace:id != "0000000000000000000000000000000A" }`:    testTraces + testTraces/4 - 1,
		`{ }`:                                                             testTraces + testTraces/4,
		`{ resource.service.name = "worker" }`:                            testTraces / 4,
		`{ status = error }`:                                              testTraces / 5,
		`{ span.http.route = "/users" }`:                                  testTraces / 2,
		`{ .http.status_code = 500 }`:                                     testTraces / 5,
		`{ kind = server } > { status = error }`:                          testTraces / 5,
		`{ event.exception.message = "deadlock" }`:                        testTraces / 5,
		`{ duration >= 100ms && kind = client }`:                          testTraces / 10,
		`{ } | count() = 2`:                                               testTraces,
		`{ name = "GET /orders" && duration = 1ms }`:                      0,
		`{ name = "GET /users" } || { resource.service.name = "worker" }`: testTraces/2 + testTraces/4,
	} {
		r := search(t, projectId, query, 1000)
		if len(r.Traces) != want {
			t.Errorf("%s: %d traces, want %d", query, len(r.Traces), want)
		}
	}

	r := search(t, projectId, `{ status = error }`, 3)
	if len(r.Traces) != 3 {
		t.Fatalf("limit 3 returned %d traces", len(r.Traces))
	}
	// The newest first: traces 35, 30 and 25.
	for i, want := range []int{35, 30, 25} {
		if got := r.Traces[i].Trace.ID; got != hex.EncodeToString(traceID(want)) {
			t.Errorf("trace %d is %s, want trace %d", i, got, want)
		}
	}
	first := r.Traces[0]
	if first.Trace.RootName() != "GET /users" || first.Trace.RootService() != "api" || len(first.Trace.Spans) != 2 {
		t.Errorf("root %q of %q with %d spans", first.Trace.RootName(), first.Trace.RootService(), len(first.Trace.Spans))
	}
	if len(first.Spansets) != 1 || first.Spansets[0].Spans[0].S.GetName() != "SELECT" {
		t.Errorf("spansets %+v", first.Spansets)
	}
}

func TestTraceReadRange(t *testing.T) {
	projectID := setupTraces(t)
	id := hex.EncodeToString(traceID(0))
	for _, tt := range []struct{ start, end time.Time }{
		{t0, t0.Add(MaxRange + time.Nanosecond)},
		{t0, t0.Add(-time.Nanosecond)},
		{time.Unix(0, math.MinInt64).Add(MaxRange), time.Unix(0, math.MinInt64).Add(MaxRange + time.Second)},
		{time.Unix(0, math.MaxInt64).Add(-time.Second), time.Unix(0, math.MaxInt64)},
	} {
		var queryErr *Error
		if _, _, err := FindTrace(t.Context(), projectID, id, tt.start, tt.end); !errors.As(err, &queryErr) || queryErr.Type != ErrorBadData {
			t.Errorf("lookup %v: %v", tt, err)
		}
	}
	if trace, _, err := FindTrace(t.Context(), projectID, id, t0, t0.Add(MaxRange)); err != nil || trace == nil {
		t.Errorf("lookup at the inclusive range limit: %v %v", trace, err)
	}
}

func TestFindTraceSQLite(t *testing.T) {
	projectId := setupTraces(t)
	tr, partial, err := FindTrace(context.Background(), projectId, hex.EncodeToString(traceID(0)), t0.Add(-time.Hour), t0.Add(time.Hour))
	if err != nil || partial {
		t.Fatal(err, partial)
	}
	if len(tr.Spans) != 2 || tr.Root.Duration() != int64(100*time.Millisecond) {
		t.Fatalf("%d spans, root duration %d: the retried version must lose", len(tr.Spans), tr.Root.Duration())
	}
	if tr, partial, err := FindTrace(context.Background(), projectId, hex.EncodeToString(traceID(0)), t0.Add(time.Hour), t0.Add(2*time.Hour)); err != nil || partial || tr != nil {
		t.Fatalf("out-of-range trace %v, partial %v, error %v", tr, partial, err)
	}
	previous := maxTraceSpans
	maxTraceSpans = 1
	t.Cleanup(func() { maxTraceSpans = previous })
	tr, partial, err = FindTrace(context.Background(), projectId, hex.EncodeToString(traceID(0)), t0.Add(-time.Hour), t0.Add(time.Hour))
	if err != nil || !partial || len(tr.Spans) != 1 {
		t.Fatalf("partial %v with %v spans: %v", partial, tr, err)
	}
}

func metrics(t *testing.T, projectId uuid.UUID, query string, start, end time.Time, step time.Duration) string {
	t.Helper()
	q, err := Parse(query)
	if err != nil {
		t.Fatal(err)
	}
	r, err := Metrics(context.Background(), MetricsRequest{ProjectId: projectId, Query: q, Start: start, End: end, Step: step})
	if err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	var out []string
	for _, s := range r.Series {
		var samples []string
		for _, sample := range s.Samples {
			samples = append(samples, fmt.Sprintf("%s=%g", sample.T.Sub(t0), sample.V))
		}
		out = append(out, s.PromString()+" "+strings.Join(samples, " "))
	}
	return strings.Join(out, "\n")
}

func TestMetricsSQLite(t *testing.T) {
	projectId := setupTraces(t)
	end := t0.Add(5 * time.Minute)
	for query, want := range map[string]string{
		// Ten traces start in each five minutes; samples look back one step.
		`{ kind = server } | count_over_time()`: `{__name__="count_over_time"} 0s=1 5m0s=10`,
		`{ kind = server } | rate() by (span.http.route)`: `{span.http.route="/orders"} 0s=0.0033333333333333335 5m0s=0.016666666666666666` + "\n" +
			`{span.http.route="/users"} 0s=0 5m0s=0.016666666666666666`,
		`{ status = error } | count_over_time() by (resource.service.name)`:  `{resource.service.name="api"} 0s=0 5m0s=2`,
		`{ kind = client } | max_over_time(duration)`:                        `{__name__="max_over_time"} 5m0s=0.1`,
		`{ kind = client } | quantile_over_time(duration, 0.5)`:              `{p="0.5"} 5m0s=0.055`,
		`{ kind = server } > { status = error } | count_over_time()`:         `{__name__="count_over_time"} 0s=0 5m0s=2`,
		`{ resource.service.name = "worker" } | count_over_time() | topk(1)`: `{__name__="count_over_time"} 0s=0 5m0s=3`,
		// Ten client spans start in the second step, two of them errors.
		`{ kind = client } | compare({ status = error }, 1)`: `{__meta_type="baseline", instrumentation:name="test"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline", resource.service.name="api"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline", span.db.system="postgresql"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline", span:kind="client"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline", span:name="SELECT"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline", span:status="unset"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline_total", instrumentation:name="nil"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline_total", resource.service.name="nil"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline_total", span.db.system="nil"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline_total", span:kind="nil"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline_total", span:name="nil"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="baseline_total", span:status="nil"} 0s=0 5m0s=8` + "\n" +
			`{__meta_type="selection", instrumentation:name="test"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection", resource.service.name="api"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection", span.db.system="postgresql"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection", span:kind="client"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection", span:name="SELECT"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection", span:status="error"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection_total", instrumentation:name="nil"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection_total", resource.service.name="nil"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection_total", span.db.system="nil"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection_total", span:kind="nil"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection_total", span:name="nil"} 0s=0 5m0s=2` + "\n" +
			`{__meta_type="selection_total", span:status="nil"} 0s=0 5m0s=2`,
		`{ kind = client } | histogram_over_time(duration) by (resource.service.name)`: `{resource.service.name="api", __bucket="0.015625"} 0s=0 5m0s=1` + "\n" +
			`{resource.service.name="api", __bucket="0.03125"} 0s=0 5m0s=2` + "\n" +
			`{resource.service.name="api", __bucket="0.0625"} 0s=0 5m0s=3` + "\n" +
			`{resource.service.name="api", __bucket="0.125"} 0s=0 5m0s=4`,
	} {
		if got := metrics(t, projectId, query, t0, end, 5*time.Minute); got != want {
			t.Errorf("%s\n got: %s\nwant: %s", query, got, want)
		}
	}

	q, _ := Parse(`{ kind = server } | rate()`)
	r, err := Metrics(context.Background(), MetricsRequest{ProjectId: projectId, Query: q, Start: t0.Add(-time.Second), End: t0.Add(10*time.Minute - time.Second)})
	if err != nil || len(r.Series) != 1 || r.Series[0].Samples[0].V != 20.0/600 {
		t.Fatalf("instant rate %+v: %v", r, err)
	}

	previous := maxSpansRead
	maxSpansRead = 10
	t.Cleanup(func() { maxSpansRead = previous })
	_, err = Metrics(context.Background(), MetricsRequest{ProjectId: projectId, Query: q, Start: t0, End: end, Step: time.Minute})
	var qerr *Error
	if !errors.As(err, &qerr) || qerr.Type != ErrorExecution {
		t.Fatalf("over the span budget: %v", err)
	}
}

func TestTagValuesFollowSpanPrecedence(t *testing.T) {
	dbtest.SetupSQLite(t)
	project := uuid.New()
	storeTrace(t, project, 1, t0, []testSpan{{
		parent: -1, attrs: []*commonpb.KeyValue{str("env", "prod")},
		resource: []*commonpb.KeyValue{str("env", "dev")},
	}})
	req := TagsRequest{ProjectId: project, Start: t0, End: t0.Add(time.Minute)}
	for tag, want := range map[string]string{".env": "prod", "span.env": "prod", "resource.env": "dev"} {
		a, _ := ParseTag(tag)
		values, err := TagValues(t.Context(), req, a)
		if err != nil || len(values) != 1 || values[0].Text() != want {
			t.Errorf("%s: got %v, %v, want only %s", tag, values, err, want)
		}
	}
}

func TestTagsSQLite(t *testing.T) {
	projectId := setupTraces(t)
	req := TagsRequest{ProjectId: projectId, Start: t0.Add(-time.Minute), End: t0.Add(time.Hour)}
	tags, err := Tags(context.Background(), req)
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(tags["span"], ","); got != "db.system,http.route,http.status_code" {
		t.Errorf("span tags %s", got)
	}
	if got := strings.Join(tags["event"], ","); got != "exception.message" {
		t.Errorf("event tags %s", got)
	}
	values := func(name string, q string) string {
		t.Helper()
		a, ok := ParseTag(name)
		if !ok {
			t.Fatalf("tag %s", name)
		}
		req := req
		if q != "" {
			req.Query, _ = Parse(q)
		}
		vs, err := TagValues(context.Background(), req, a)
		if err != nil {
			t.Fatal(err)
		}
		var out []string
		for _, v := range vs {
			out = append(out, v.TypeName()+":"+v.Text())
		}
		return strings.Join(out, ",")
	}
	for _, c := range [][3]string{
		{"resource.service.name", "", "string:api,string:worker"},
		{"service.name", "", "string:api,string:worker"},
		{"span.http.status_code", "", "int:200,int:500"},
		{"name", `{ resource.service.name = "worker" }`, "string:sync"},
		{"status", "", "keyword:error,keyword:ok,keyword:unset"},
		{"rootServiceName", "", "string:api,string:worker"},
	} {
		if got := values(c[0], c[1]); got != c[2] {
			t.Errorf("values of %s: %s, want %s", c[0], got, c[2])
		}
	}
}

func TestSearchPagesAndTraceWindow(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	old := maxSliceTraces
	maxSliceTraces = 1
	t.Cleanup(func() { maxSliceTraces = old })
	storeTrace(t, p, 1, t0, []testSpan{{name: "first", parent: -1}, {name: "latest child", startMs: 240000}})
	storeTrace(t, p, 2, t0.Add(3*time.Minute), []testSpan{{name: "later root", parent: -1}})
	if r := search(t, p, "{}", 1); len(r.Traces) != 1 || r.Traces[0].Trace.RootName() != "later root" {
		t.Fatalf("trace ordering: %+v", r)
	}
	if r := search(t, p, "{} | count() = 1", 1); len(r.Traces) != 1 || r.Traces[0].Trace.RootName() != "later root" {
		t.Fatalf("candidate paging: %+v", r)
	}

	storeTrace(t, p, 3, t0.Add(-40*time.Hour), []testSpan{{name: "long", parent: -1}, {name: "late", startMs: (35 * time.Hour).Milliseconds()}})
	q, _ := Parse(`{} | count() = 2`)
	r, err := Search(t.Context(), SearchRequest{ProjectId: p, Query: q, Start: t0.Add(-41 * time.Hour), End: t0.Add(-time.Hour)})
	if err != nil || len(r.Traces) != 1 || r.Traces[0].Trace.RootName() != "long" {
		t.Fatalf("whole trace: %+v %v", r, err)
	}
	q, _ = Parse(`{ name = "first" }`)
	r, err = Search(t.Context(), SearchRequest{ProjectId: p, Query: q, Start: t0.Add(time.Nanosecond), End: t0.Add(time.Second)})
	if err != nil || len(r.Traces) != 0 {
		t.Fatalf("start boundary: %+v %v", r, err)
	}
}

func TestTraceQLScope(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	storeTrace(t, p, 1, t0, []testSpan{
		{name: "outside", parent: -1, resource: []*commonpb.KeyValue{str("account", "b")}},
		{name: "inside", parent: 0, startMs: 1000, durMs: 1, attrs: []*commonpb.KeyValue{str("account", "a")}},
		{name: "conflict", parent: 1, startMs: 2000, resource: []*commonpb.KeyValue{str("account", "b")}, attrs: []*commonpb.KeyValue{str("account", "a")}},
	})
	for text, want := range map[string]int{
		`{trace:rootName = "outside"} | count_over_time()`: 0,
		`{trace:duration > 100ms} | count_over_time()`:     0,
		`{childCount > 0} | count_over_time()`:             0,
		`{} | count_over_time() by (trace:rootService)`:    1,
	} {
		q, err := Parse(text)
		if err != nil {
			t.Fatal(err)
		}
		res, err := Metrics(t.Context(), MetricsRequest{ProjectId: p, Query: q.WithTagFilters(map[string]string{"account": "a"}), Start: t0.Add(-time.Second), End: t0.Add(time.Minute)})
		if err != nil || len(res.Series) != want {
			t.Fatalf("%s: %+v %v", text, res, err)
		}
		if want == 1 && (!res.Series[0].Labels[0].Value.IsNil() || res.Series[0].Samples[0].V != 1) {
			t.Fatalf("cross-scope series: %+v", res.Series)
		}
	}
}

func TestMetricBudgetsAndMissingBuckets(t *testing.T) {
	project := setupTraces(t)
	run := func(text string, sparse bool) (*MetricsResult, error) {
		q, err := Parse(text)
		if err != nil {
			t.Fatal(err)
		}
		return Metrics(t.Context(), MetricsRequest{ProjectId: project, Query: q, Start: t0, End: t0.Add(time.Minute), Step: time.Minute, Sparse: sparse})
	}
	for _, fn := range []string{"rate()", "count_over_time()"} {
		for _, sparse := range []bool{false, true} {
			r, err := run("{status=error} | "+fn, sparse)
			if err != nil || len(r.Series) != 1 || len(r.Series[0].Samples) != map[bool]int{false: 2, true: 1}[sparse] || !r.Series[0].Samples[len(r.Series[0].Samples)-1].T.Equal(t0.Add(time.Minute)) {
				t.Fatalf("%s sparse=%t: %+v %v", fn, sparse, r, err)
			}
		}
	}
	oldPoints, oldSeries := maxMetricPoints, maxSeries
	t.Cleanup(func() { maxMetricPoints, maxSeries = oldPoints, oldSeries })
	for _, limits := range [][2]int{{3, 100}, {1000, 1}} {
		maxMetricPoints, maxSeries = limits[0], limits[1]
		for _, text := range []string{`{} | count_over_time() by (name)`, `{} | quantile_over_time(duration,.5,.9)`, `{} | compare({status=error})`} {
			_, err := run(text, false)
			var qerr *Error
			if !errors.As(err, &qerr) || qerr.Type != ErrorExecution {
				t.Fatalf("%s: limits %v, got %v", text, limits, err)
			}
		}
	}
}

func TestTagFilterAndEventProjection(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	items := make([]*commonpb.AnyValue, MaxTagValues+5)
	for i := range items {
		items[i] = num("n", int64(i)).Value
	}
	tags := &commonpb.KeyValue{Key: "items", Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_ArrayValue{ArrayValue: &commonpb.ArrayValue{Values: items}}}}
	storeTrace(t, p, 1, t0, []testSpan{{
		name: "a", parent: -1, attrs: []*commonpb.KeyValue{tags},
		events: []*tracepb.Span_Event{
			{Name: "other", Attributes: []*commonpb.KeyValue{str("id", "wrong"), str("unrelated", "x")}},
			{Name: "wanted", Attributes: []*commonpb.KeyValue{str("id", "right")}},
			{Name: "wanted", Attributes: []*commonpb.KeyValue{str("id", "also")}},
		},
		links: []*tracepb.Span_Link{
			{Attributes: []*commonpb.KeyValue{str("id", "wrong"), str("other", "y")}},
			{Attributes: []*commonpb.KeyValue{str("id", "right")}},
		},
	}})
	req := TagsRequest{ProjectId: p, Start: t0.Add(-time.Minute), End: t0.Add(time.Minute)}
	values, err := TagValues(t.Context(), req, Attribute{Name: "items"})
	if err != nil || len(values) != MaxTagValues {
		t.Fatalf("array tag count %d %v", len(values), err)
	}
	req.Query, _ = Parse(`{trace:rootName="other"}`)
	if _, err := Tags(t.Context(), req); err == nil {
		t.Fatal("trace-level tag filter ignored")
	}
	req.Query, _ = Parse(`{event:name="wanted"}`)
	tag, _ := ParseTag("event.id")
	ids, err := TagValues(t.Context(), req, tag)
	if err != nil || len(ids) != 2 || ids[0].S != "also" || ids[1].S != "right" {
		t.Fatalf("matching events: %+v %v", ids, err)
	}
	tagsByScope, err := Tags(t.Context(), req)
	if err != nil || strings.Join(tagsByScope["event"], ",") != "id" {
		t.Fatalf("tags from unrelated events: %+v %v", tagsByScope, err)
	}
	req.Query, _ = Parse(`{event:name="wanted" && event.id=link.id}`)
	for _, scope := range []string{"event", "link"} {
		tag, _ := ParseTag(scope + ".id")
		ids, err := TagValues(t.Context(), req, tag)
		if err != nil || len(ids) != 1 || ids[0].S != "right" {
			t.Fatalf("matching %s: %+v %v", scope, ids, err)
		}
	}
	q := `{event:name="wanted"} | select(event.id)`
	r := search(t, p, q, 1)
	span := r.Traces[0].Spansets[0].Spans[0]
	parsed, _ := Parse(q)
	attrs := parsed.ResultAttributes()
	if attrs[0].Value(span).S != "wanted" || attrs[1].Value(span).S != "right" {
		t.Fatal("event projection lost the matching event")
	}
}

func TestStructuralQueryAcrossTimeBoundary(t *testing.T) {
	project := setupTraces(t)
	start, end := t0.Add(time.Millisecond), t0.Add(20*time.Millisecond)
	for _, text := range []string{
		`{kind=server} > {}`,
		`{name="SELECT"} && {kind=server}`,
		`{name="SELECT"} &< {kind=server}`,
	} {
		q, err := Parse(text)
		if err != nil {
			t.Fatal(err)
		}
		search, err := Search(t.Context(), SearchRequest{ProjectId: project, Query: q, Start: start, End: end})
		if err != nil || len(search.Traces) != 1 {
			t.Errorf("%s: search returned %+v, %v", text, search, err)
		}
		q, err = Parse(text + " | count_over_time()")
		if err != nil {
			t.Fatal(err)
		}
		result, err := Metrics(t.Context(), MetricsRequest{ProjectId: project, Query: q, Start: start, End: end})
		if err != nil || len(result.Series) != 1 || result.Series[0].Samples[0].V != 1 {
			t.Errorf("%s: metrics returned %+v, %v", text, result, err)
		}
	}
}

func TestSearchLongPredicate(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	storeTrace(t, p, 1, t0, []testSpan{{name: "target", parent: -1}})
	storeTrace(t, p, 2, t0, []testSpan{{name: "other", parent: -1}})
	query := "{" + strings.Repeat(`name="a" || `, 1050) + `name="target"}`
	if r := search(t, p, query, 10); len(r.Traces) != 1 || r.Traces[0].Trace.RootName() != "target" {
		t.Fatal("the complete disjunction must still be checked in Go")
	}
}

func TestPartialTraceUsesWinningRetry(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	old := maxTraceSpans
	maxTraceSpans = 1
	t.Cleanup(func() { maxTraceSpans = old })
	storeTrace(t, p, 1, t0, []testSpan{{name: "old", parent: -1, durMs: 1}, {name: "next", parent: 0, startMs: 1}})
	storeTrace(t, p, 1, t0, []testSpan{{name: "winner", parent: -1, startMs: 2, durMs: 2}})
	trace, partial, err := FindTrace(t.Context(), p, hex.EncodeToString(traceID(1)), t0, t0.Add(time.Minute))
	if err != nil || !partial || trace == nil || len(trace.Spans) != 1 || trace.Spans[0].S.Name != "winner" {
		t.Fatalf("partial trace used an obsolete span: %v %v %v", trace, partial, err)
	}
}

func TestLegacyTagSearch(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	storeTrace(t, p, 1, t0, []testSpan{
		{name: "GET /orders", parent: -1, durMs: 100, attrs: []*commonpb.KeyValue{str("http.url", "https://www.example.org/api")}},
		{name: "finish", startMs: 1900, durMs: 100},
	})
	for _, tc := range []struct {
		tags         string
		lower, upper time.Duration
		want         int
	}{
		{"http.url=EXAMPLE.Org name=ORDER", time.Second, 2 * time.Second, 1},
		{"http.url=example", 0, time.Second, 0},
		{"http.url=example.*", 0, 0, 0},
	} {
		text, err := FromTagSearch(tc.tags, tc.lower, tc.upper)
		if err != nil {
			t.Fatal(err)
		}
		if r := search(t, p, text, 1); len(r.Traces) != tc.want {
			t.Errorf("%s found %d traces, want %d", text, len(r.Traces), tc.want)
		}
	}
}
