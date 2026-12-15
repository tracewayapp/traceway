//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package tracequery

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"math"
	"strconv"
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

func TestMetricFilters(t *testing.T) {
	projectId := setupTraces(t)
	for query, want := range map[string]int{
		`{ trace:id = "0000000000000000000000000000000A" }`:     2,
		`{ "00000000-0000-0000-0000-00000000000A" = trace:id }`: 2,
		`{ trace:id != "0000000000000000000000000000000A" }`:    2*testTraces + testTraces/4 - 2,
		`{ }`:                                                             2*testTraces + testTraces/4,
		`{ resource.service.name = "worker" }`:                            testTraces / 4,
		`{ status = error }`:                                              testTraces / 5,
		`{ span.http.route = "/users" }`:                                  testTraces / 2,
		`{ .http.status_code = 500 }`:                                     testTraces / 5,
		`{ kind = server } > { status = error }`:                          testTraces / 5,
		`{ event.exception.message = "deadlock" }`:                        testTraces / 5,
		`{ duration >= 100ms && kind = client }`:                          testTraces / 10,
		`{ } | count() = 2`:                                               2 * testTraces,
		`{ name = "GET /orders" && duration = 1ms }`:                      0,
		`{ name = "GET /users" } || { resource.service.name = "worker" }`: testTraces/2 + testTraces/4,
	} {
		got := metrics(t, projectId, query+" | count_over_time()", t0.Add(-time.Minute), t0.Add(time.Hour), 0)
		if want == 0 && got == "" {
			continue
		}
		if got != fmt.Sprintf(`{} 1h0m0s=%d`, want) {
			t.Errorf("%s: %s, want %d spans", query, got, want)
		}
	}
}

func TestTraceReadRange(t *testing.T) {
	for _, tt := range []struct{ start, end time.Time }{
		{t0, t0.Add(MaxRange + time.Nanosecond)},
		{t0, t0.Add(-time.Nanosecond)},
		{time.Unix(0, math.MinInt64).Add(MaxRange), time.Unix(0, math.MinInt64).Add(MaxRange + time.Second)},
		{time.Unix(0, math.MaxInt64).Add(-time.Second), time.Unix(0, math.MaxInt64)},
	} {
		var queryErr *Error
		if err := validateRange(tt.start, tt.end); !errors.As(err, &queryErr) || queryErr.Type != ErrorBadData {
			t.Errorf("lookup %v: %v", tt, err)
		}
	}
	if err := validateRange(t0, t0.Add(MaxRange)); err != nil {
		t.Errorf("lookup at the inclusive range limit: %v", err)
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
		out = append(out, s.testLabels()+" "+strings.Join(samples, " "))
	}
	return strings.Join(out, "\n")
}

func TestMetricsSQLite(t *testing.T) {
	projectId := setupTraces(t)
	end := t0.Add(5 * time.Minute)
	for query, want := range map[string]string{
		// Ten traces start in each five minutes; samples look back one step.
		`{ kind = server } | count_over_time()`: `{} 0s=1 5m0s=10`,
		`{ kind = server } | rate() by (span.http.route)`: `{span.http.route="/orders"} 0s=0.0033333333333333335 5m0s=0.016666666666666666` + "\n" +
			`{span.http.route="/users"} 0s=0 5m0s=0.016666666666666666`,
		`{ status = error } | count_over_time() by (resource.service.name)`:  `{resource.service.name="api"} 0s=0 5m0s=2`,
		`{ kind = client } | max_over_time(duration)`:                        `{} 5m0s=0.1`,
		`{ kind = client } | quantile_over_time(duration, 0.5)`:              `{p="0.5"} 5m0s=0.055`,
		`{ kind = server } > { status = error } | count_over_time()`:         `{} 0s=0 5m0s=2`,
		`{ resource.service.name = "worker" } | count_over_time() | topk(1)`: `{} 0s=0 5m0s=3`,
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
	run := func(text string) (*MetricsResult, error) {
		q, err := Parse(text)
		if err != nil {
			t.Fatal(err)
		}
		return Metrics(t.Context(), MetricsRequest{ProjectId: project, Query: q, Start: t0, End: t0.Add(time.Minute), Step: time.Minute})
	}
	for _, fn := range []string{"rate()", "count_over_time()"} {
		r, err := run("{status=error} | " + fn)
		if err != nil || len(r.Series) != 1 || len(r.Series[0].Samples) != 2 || r.Series[0].Samples[0].V != 0 || r.Series[0].Samples[1].V == 0 {
			t.Fatalf("%s: %+v %v", fn, r, err)
		}
	}
	oldPoints, oldSeries := maxMetricPoints, maxSeries
	t.Cleanup(func() { maxMetricPoints, maxSeries = oldPoints, oldSeries })
	for _, limits := range [][2]int{{3, 100}, {1000, 1}} {
		maxMetricPoints, maxSeries = limits[0], limits[1]
		for _, text := range []string{`{} | count_over_time() by (name)`, `{} | quantile_over_time(duration,.5,.9)`, `{} | compare({status=error})`} {
			_, err := run(text)
			var qerr *Error
			if !errors.As(err, &qerr) || qerr.Type != ErrorExecution {
				t.Fatalf("%s: limits %v, got %v", text, limits, err)
			}
		}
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
		q, err := Parse(text + " | count_over_time()")
		if err != nil {
			t.Fatal(err)
		}
		result, err := Metrics(t.Context(), MetricsRequest{ProjectId: project, Query: q, Start: start, End: end})
		if err != nil || len(result.Series) != 1 || result.Series[0].Samples[0].V != 1 {
			t.Errorf("%s: metrics returned %+v, %v", text, result, err)
		}
	}
}

func TestLongPredicate(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	storeTrace(t, p, 1, t0, []testSpan{{name: "target", parent: -1}})
	storeTrace(t, p, 2, t0, []testSpan{{name: "other", parent: -1}})
	query := "{" + strings.Repeat(`name="a" || `, 1050) + `name="target"}`
	if got := metrics(t, p, query+" | count_over_time()", t0.Add(-time.Second), t0.Add(time.Second), 0); got != `{} 1s=1` {
		t.Fatal("the complete disjunction must still be checked in Go")
	}
}

func (s Series) testLabels() string {
	parts := make([]string, 0, len(s.Labels))
	for _, l := range s.Labels {
		parts = append(parts, l.Key+"="+strconv.Quote(l.Value.Text()))
	}
	return "{" + strings.Join(parts, ", ") + "}"
}

func TestNativeSpanIdentity(t *testing.T) {
	dbtest.SetupSQLite(t)
	project := uuid.New()
	root := models.Span{ProjectId: project, TraceId: fmt.Sprintf("%032x", 1), SpanId: fmt.Sprintf("%032x", 2), Name: "root", StartTime: t0, Duration: time.Second}
	child := root
	child.Name, child.SpanId, child.ParentSpanId = "child", fmt.Sprintf("%032x", 3), root.SpanId
	if rejected, err := telemetry.OtelSpanRepository.InsertAsync(t.Context(), []models.OtelSpan{{Span: root}, {Span: child}}); err != nil || rejected != 0 {
		t.Fatalf("insert: %v %v", rejected, err)
	}
	for _, text := range []string{
		fmt.Sprintf(`{span:id = %q} > {span:parentID = %q}`, root.SpanId, root.SpanId),
		fmt.Sprintf(`{span.traceway.native.span_id = %q}`, child.SpanId),
		fmt.Sprintf(`{span.traceway.native.parent_span_id = %q}`, root.SpanId),
	} {
		got := metrics(t, project, text+" | count_over_time() by (span:id)", t0.Add(-time.Second), t0.Add(time.Second), 0)
		if want := fmt.Sprintf(`{span:id=%q} 1s=1`, child.SpanId); got != want {
			t.Errorf("%s: got %s, want %s", text, got, want)
		}
	}
}

func TestTraceQLDoesNotExposeSymbolicationMetadata(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	attrs := []*commonpb.KeyValue{str(shared.DebugIdsAttribute, "private")}
	storeTrace(t, p, 1, t0, []testSpan{{name: "root", parent: -1, resource: attrs, attrs: attrs, events: []*tracepb.Span_Event{{Attributes: attrs}}}})
	for _, text := range []string{`{} | compare({})`, `{} | count_over_time() by (span.traceway.debug_ids)`, `{event.traceway.debug_ids != nil} | count_over_time()`} {
		got := metrics(t, p, text, t0.Add(-time.Second), t0.Add(time.Second), 0)
		if strings.Contains(got, "private") || (strings.HasPrefix(text, "{event.") && got != "") {
			t.Errorf("%s exposed symbolication metadata: %s", text, got)
		}
	}
}
