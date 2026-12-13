//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package tracequery

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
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

func TestFindTraceSQLite(t *testing.T) {
	projectId := setupTraces(t)
	tr, partial, err := FindTrace(context.Background(), projectId, hex.EncodeToString(traceID(0)), t0.Add(-time.Hour), t0.Add(time.Hour))
	if err != nil || partial {
		t.Fatal(err, partial)
	}
	if len(tr.Spans) != 2 || tr.Root.Duration() != int64(100*time.Millisecond) {
		t.Fatalf("%d spans, root duration %d: the retried version must lose", len(tr.Spans), tr.Root.Duration())
	}
	if tr, _, _ := FindTrace(context.Background(), projectId, hex.EncodeToString(traceID(0)), t0.Add(time.Hour), t0.Add(2*time.Hour)); tr != nil {
		t.Fatal("a trace outside the range was found")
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
