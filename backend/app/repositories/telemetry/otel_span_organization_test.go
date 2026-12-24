package telemetry

import (
	"context"
	"encoding/hex"
	"fmt"
	"math"
	"slices"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
)

type organizationSpans struct {
	web, api, jobs, stranger uuid.UUID
	now                      time.Time
	spans                    []models.OtelSpan
}

func (o *organizationSpans) add(project, trace uuid.UUID, parent *uuid.UUID, service, name string, kind int32, start, duration time.Duration, change func(*models.OtelSpan)) *uuid.UUID {
	id := uuid.New()
	span := canonicalSpan(project, trace, id, parent)
	span.ServiceName, span.Name, span.SpanKind, span.Duration = service, name, kind, duration
	span.StartTime = o.now.Add(-10 * time.Minute).Add(start)
	span.RecordedAt = span.StartTime
	if change != nil {
		change(&span)
	}
	o.spans = append(o.spans, span)
	return &id
}

func attributes(pairs ...string) func(*models.OtelSpan) {
	return func(span *models.OtelSpan) {
		span.Attributes = map[string]string{}
		for i := 0; i < len(pairs); i += 2 {
			span.Attributes[pairs[i]] = pairs[i+1]
		}
	}
}

// failing marks the span failed. The message travels in the OTLP span, so the span carries its whole source.
func failing(message string, change func(*models.OtelSpan)) func(*models.OtelSpan) {
	return func(span *models.OtelSpan) {
		if change != nil {
			change(span)
		}
		span.StatusCode = 2
		if message == "" {
			return
		}
		traceId, _ := hex.DecodeString(span.TraceId)
		spanId, _ := hex.DecodeString(span.SpanId)
		parentId, _ := hex.DecodeString(span.ParentSpanId)
		start := uint64(span.StartTime.UnixNano())
		span.OTLP = &tracepb.Span{TraceId: traceId, SpanId: spanId, ParentSpanId: parentId, Name: span.Name, Kind: tracepb.Span_SpanKind(span.SpanKind),
			StartTimeUnixNano: start, EndTimeUnixNano: start + uint64(span.Duration), Status: &tracepb.Status{Code: tracepb.Status_STATUS_CODE_ERROR, Message: message}}
		for key, value := range span.Attributes {
			span.OTLP.Attributes = append(span.OTLP.Attributes, &commonpb.KeyValue{Key: key, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: value}}})
		}
	}
}

// checkout sends one request through the browser, the API and the worker: a database call, a card provider known only
// by its URL, and a message the worker picks up.
func (o *organizationSpans) checkout(start time.Duration, cardFails bool) uuid.UUID {
	trace := uuid.New()
	card := attributes("url.full", "https://cards.test/v1/charges?id=1")
	var api func(*models.OtelSpan)
	if cardFails {
		card, api = failing("card declined", card), failing("", nil)
	}
	click := o.add(o.web, trace, nil, "shop", "POST /checkout", 3, start, 400*time.Millisecond, attributes("server.address", "api.test"))
	serve := o.add(o.api, trace, click, "api", "POST /checkout", 2, start+20*time.Millisecond, 300*time.Millisecond, api)
	o.add(o.api, trace, serve, "api", "INSERT orders", 3, start+30*time.Millisecond, 10*time.Millisecond, attributes("db.system.name", "postgresql", "server.address", "pg.test", "db.namespace", "orders"))
	o.add(o.api, trace, serve, "api", "POST", 3, start+50*time.Millisecond, 100*time.Millisecond, card)
	publish := o.add(o.api, trace, serve, "api", "orders publish", 4, start+200*time.Millisecond, 5*time.Millisecond, attributes("messaging.system", "kafka", "messaging.destination.name", "orders"))
	o.add(o.jobs, trace, publish, "worker", "orders process", 5, start+250*time.Millisecond, 900*time.Millisecond, nil)
	return trace
}

func newOrganizationSpans(t *testing.T) *organizationSpans {
	t.Helper()
	setupTestDB(t)
	return &organizationSpans{web: uuid.New(), api: uuid.New(), jobs: uuid.New(), stranger: uuid.New(), now: time.Now().UTC().Truncate(time.Microsecond)}
}

func (o *organizationSpans) store(t *testing.T) {
	t.Helper()
	if _, err := OtelSpanRepository.InsertAsync(context.Background(), o.spans); err != nil {
		t.Fatal(err)
	}
}

func (o *organizationSpans) mapQuery() shared.ServiceMapQuery {
	return shared.ServiceMapQuery{ProjectIds: []uuid.UUID{o.web, o.api, o.jobs}, From: o.now.Add(-time.Hour), To: o.now}
}

func describeMap(found *shared.ServiceMap) (nodes, edges []string) {
	names := map[string]string{}
	for _, node := range found.Nodes {
		names[node.Id] = node.Name
		nodes = append(nodes, fmt.Sprintf("%s %s %s calls=%d errors=%d roots=%d", node.Kind, node.System, node.Name, node.Calls, node.Errors, node.Roots))
	}
	for _, edge := range found.Edges {
		edges = append(edges, fmt.Sprintf("%s > %s calls=%d errors=%d avg=%.0f", names[edge.From], names[edge.To], edge.Calls, edge.Errors, edge.AvgMs))
	}
	slices.Sort(nodes)
	slices.Sort(edges)
	return nodes, edges
}

func sameLines(t *testing.T, what string, got, want []string) {
	t.Helper()
	slices.Sort(want)
	if !slices.Equal(got, want) {
		t.Errorf("%s:\n got %q\nwant %q", what, got, want)
	}
}

func TestServiceMap(t *testing.T) {
	o := newOrganizationSpans(t)
	o.checkout(0, false)
	o.checkout(time.Second, true)
	// A consumer whose producer passed no context still hangs on the queue, and a second service named "api" is another one.
	o.add(o.jobs, uuid.New(), nil, "mailer", "orders process", 5, 0, 50*time.Millisecond, attributes("messaging.system", "kafka", "messaging.destination.name", "invoices"))
	o.add(o.api, uuid.New(), nil, "api", "invoices publish", 4, 0, time.Millisecond, attributes("messaging.system", "kafka", "messaging.destination.name", "invoices"))
	o.add(o.jobs, uuid.New(), nil, "api", "GET /health", 2, 0, time.Millisecond, nil)
	// Only the consumers of this queue are traced.
	o.add(o.jobs, uuid.New(), nil, "mailer", "receipts process", 5, 0, 50*time.Millisecond, attributes("messaging.system", "kafka", "messaging.destination.name", "receipts"))
	// Nothing says where this call went, so it is no connection.
	o.add(o.jobs, uuid.New(), nil, "worker", "call", 3, 0, time.Millisecond, nil)
	o.add(o.stranger, uuid.New(), nil, "stranger", "GET /", 2, 0, time.Millisecond, nil)
	old := o.now.Add(-3 * time.Hour)
	o.add(o.api, uuid.New(), nil, "long ago", "GET /", 2, 0, time.Millisecond, func(span *models.OtelSpan) { span.StartTime, span.RecordedAt = old, old })
	o.store(t)

	found, err := OtelSpanRepository.ServiceMap(context.Background(), o.mapQuery())
	if err != nil {
		t.Fatal(err)
	}
	nodes, edges := describeMap(found)
	sameLines(t, "nodes", nodes, []string{
		"service  shop calls=2 errors=0 roots=2",
		"service  api calls=3 errors=1 roots=1",
		"service  api calls=1 errors=0 roots=1",
		"service  worker calls=3 errors=0 roots=1",
		"service  mailer calls=2 errors=0 roots=2",
		"database postgresql pg.test calls=2 errors=0 roots=0",
		"host  cards.test calls=2 errors=1 roots=0",
		"queue kafka invoices calls=1 errors=0 roots=0",
		"queue kafka receipts calls=1 errors=0 roots=0",
	})
	sameLines(t, "edges", edges, []string{
		"shop > api calls=2 errors=1 avg=300",
		"api > worker calls=2 errors=0 avg=900",
		"api > pg.test calls=2 errors=0 avg=10",
		"api > cards.test calls=2 errors=1 avg=100",
		"api > invoices calls=1 errors=0 avg=1",
		"invoices > mailer calls=1 errors=0 avg=50",
		"receipts > mailer calls=1 errors=0 avg=50",
	})
	if found.SampledShare != 1 || found.Truncated {
		t.Errorf("a small map is read whole: %+v", found)
	}
	for _, node := range found.Nodes {
		if node.Name == "shop" && math.Abs(node.P95Ms-400) > 400*0.03 {
			t.Errorf("p95 of shop = %v, want about 400", node.P95Ms)
		}
	}
	if empty, err := OtelSpanRepository.ServiceMap(context.Background(), shared.ServiceMapQuery{}); err != nil || empty.Nodes == nil || len(empty.Nodes) != 0 {
		t.Errorf("an organization without projects has an empty map: %+v %v", empty, err)
	}
}

func TestServiceMapOfOneTrace(t *testing.T) {
	o := newOrganizationSpans(t)
	trace := o.checkout(0, true)
	o.checkout(time.Second, false)
	o.store(t)
	query := o.mapQuery()
	query.TraceId = canonicalSpan(o.web, trace, uuid.New(), nil).TraceId
	query.From, query.To = o.now.Add(-24*time.Hour), o.now.Add(24*time.Hour)
	found, err := OtelSpanRepository.ServiceMap(context.Background(), query)
	if err != nil {
		t.Fatal(err)
	}
	_, edges := describeMap(found)
	sameLines(t, "edges", edges, []string{
		"shop > api calls=1 errors=1 avg=300",
		"api > worker calls=1 errors=0 avg=900",
		"api > pg.test calls=1 errors=0 avg=10",
		"api > cards.test calls=1 errors=1 avg=100",
	})
	ids := map[string]string{}
	for _, span := range o.spans {
		ids[span.SpanId] = span.Name
	}
	for _, edge := range found.Edges {
		if ids[edge.SpanId] == "" {
			t.Errorf("connection %s > %s names no span of the trace: %q", edge.From, edge.To, edge.SpanId)
		}
	}
}

func TestServiceMapSamplesWholeTraces(t *testing.T) {
	o := newOrganizationSpans(t)
	const requests = 400
	for i := range requests {
		o.checkout(time.Duration(i)*time.Millisecond, false)
	}
	o.store(t)
	query := o.mapQuery()
	query.SpanBudget = int64(len(o.spans) / 2)
	found, err := OtelSpanRepository.ServiceMap(context.Background(), query)
	if err != nil {
		t.Fatal(err)
	}
	if found.SampledShare != 0.5 {
		t.Fatalf("sampled share = %v, want half", found.SampledShare)
	}
	calls := map[string]int64{}
	for _, node := range found.Nodes {
		calls[node.Name] = node.Calls
	}
	if len(found.Nodes) != 5 || len(found.Edges) != 4 {
		t.Errorf("a sample of whole traces keeps every connection: %d nodes, %d edges", len(found.Nodes), len(found.Edges))
	}
	if calls["shop"] != calls["api"] || calls["api"] != calls["worker"] {
		t.Errorf("a kept trace is kept in every service: %v", calls)
	}
	if calls["shop"] < requests*7/10 || calls["shop"] > requests*13/10 {
		t.Errorf("counts are scaled back up: %d, want about %d", calls["shop"], requests)
	}
}

func TestTraceList(t *testing.T) {
	o := newOrganizationSpans(t)
	first := o.checkout(0, true)
	second := o.checkout(time.Minute, false)
	alone := uuid.New()
	o.add(o.api, alone, nil, "api", "GET /health", 2, 2*time.Minute, 3*time.Second, nil)
	// A trace that is only shared with a project of someone else does not pass through two of these.
	foreign := uuid.New()
	parent := o.add(o.stranger, foreign, nil, "stranger", "GET /", 2, 3*time.Minute, time.Second, nil)
	o.add(o.api, foreign, parent, "api", "GET /shared", 2, 3*time.Minute, time.Second, nil)
	o.store(t)
	idOf := func(trace uuid.UUID) string { return canonicalSpan(o.api, trace, uuid.New(), nil).TraceId }

	base := shared.TraceListQuery{ProjectIds: []uuid.UUID{o.web, o.api, o.jobs}, From: o.now.Add(-time.Hour), To: o.now, Page: 1, PageSize: 20}
	list := func(change func(*shared.TraceListQuery)) ([]shared.TraceListItem, int64) {
		t.Helper()
		query := base
		change(&query)
		items, total, err := OtelSpanRepository.ListTraces(context.Background(), query)
		if err != nil {
			t.Fatal(err)
		}
		return items, total
	}
	yes, no := true, false
	for _, test := range []struct {
		name   string
		change func(*shared.TraceListQuery)
		want   []uuid.UUID
	}{
		{"every trace, newest first", func(*shared.TraceListQuery) {}, []uuid.UUID{foreign, alone, second, first}},
		{"slowest first", func(q *shared.TraceListQuery) { q.SlowestFirst = true; q.Through = &o.jobs; q.MaxDuration = time.Hour }, nil},
		{"across projects", func(q *shared.TraceListQuery) { q.AcrossProjects = true }, []uuid.UUID{second, first}},
		{"through the worker", func(q *shared.TraceListQuery) { q.Through = &o.jobs }, []uuid.UUID{second, first}},
		{"failed", func(q *shared.TraceListQuery) { q.Failed = &yes }, []uuid.UUID{first}},
		{"succeeded", func(q *shared.TraceListQuery) { q.Failed = &no }, []uuid.UUID{foreign, alone, second}},
		{"by request name", func(q *shared.TraceListQuery) { q.Search = "HEALTH" }, []uuid.UUID{alone}},
		{"by the name of a call, which is no request", func(q *shared.TraceListQuery) { q.Search = "INSERT" }, []uuid.UUID{}},
		{"by service", func(q *shared.TraceListQuery) { q.Service = "worker"; q.AcrossProjects = true }, []uuid.UUID{second, first}},
		{"by id", func(q *shared.TraceListQuery) { q.TraceId = idOf(first) }, []uuid.UUID{first}},
		{"slower than two seconds", func(q *shared.TraceListQuery) { q.MinDuration = 2 * time.Second }, []uuid.UUID{alone}},
		{"faster than two seconds", func(q *shared.TraceListQuery) { q.MaxDuration = 2 * time.Second }, []uuid.UUID{foreign, second, first}},
		{"second page", func(q *shared.TraceListQuery) { q.Page, q.PageSize = 2, 3 }, []uuid.UUID{first}},
	} {
		items, total := list(test.change)
		if test.want == nil {
			if len(items) != 2 {
				t.Errorf("%s: %d traces", test.name, len(items))
			}
			continue
		}
		var got, want []string
		for _, item := range items {
			got = append(got, item.TraceId)
		}
		for _, trace := range test.want {
			want = append(want, idOf(trace))
		}
		if !slices.Equal(got, want) {
			t.Errorf("%s: got %v, want %v", test.name, got, want)
		}
		if wantTotal := int64(len(want)); test.name != "second page" && total != wantTotal {
			t.Errorf("%s: total %d, want %d", test.name, total, wantTotal)
		} else if test.name == "second page" && total != 4 {
			t.Errorf("second page: total %d, want 4", total)
		}
	}

	items, _ := list(func(q *shared.TraceListQuery) { q.TraceId = idOf(first) })
	item := items[0]
	if item.Name != "POST /checkout" || item.ProjectId != o.web || item.Spans != 6 || item.DurationMs != 1150 {
		t.Errorf("the row starts at the browser and lasts until the worker is done: %+v", item)
	}
	if !item.StartedAt.Equal(o.now.Add(-10 * time.Minute)) {
		t.Errorf("started at %v", item.StartedAt)
	}
	if item.Error == nil || item.Error.Message != "card declined" || item.Error.ProjectId != o.api {
		t.Errorf("the error with a message is the one shown: %+v", item.Error)
	}
	if len(item.Parts) != 3 || item.Parts[0].ServiceName != "shop" || item.Parts[1].StartMs != 20 || item.Parts[1].EndMs != 320 || item.Parts[1].Errors != 2 || item.Parts[2].EndMs != 1150 {
		t.Errorf("parts: %+v", item.Parts)
	}
	slowest, _ := list(func(q *shared.TraceListQuery) { q.SlowestFirst = true })
	if slowest[0].TraceId != idOf(alone) {
		t.Errorf("slowest first starts with %s", slowest[0].Name)
	}
}

func TestLogsCountByProject(t *testing.T) {
	setupTestDB(t)
	api, jobs, stranger := uuid.New(), uuid.New(), uuid.New()
	now := time.Now().UTC()
	record := func(project uuid.UUID, severity uint8) models.LogRecord {
		return models.LogRecord{Id: uuid.New(), ProjectId: project, Timestamp: now.Add(-time.Minute), SeverityNumber: severity, Body: "stock reserved", ServiceName: "svc"}
	}
	if err := LogRecordRepository.InsertAsync(context.Background(), []models.LogRecord{record(api, 9), record(api, 17), record(jobs, 17), record(stranger, 17)}); err != nil {
		t.Fatal(err)
	}
	params := LogSearchParams{ProjectIds: []uuid.UUID{api, jobs}, FromDate: now.Add(-time.Hour), ToDate: now, MinSeverity: 9}
	counts, err := LogRecordRepository.CountByProject(context.Background(), params)
	if err != nil || len(counts) != 2 || counts[api] != 2 || counts[jobs] != 1 {
		t.Fatalf("counts = %v %v", counts, err)
	}
	params.MinSeverity = 17
	if counts, err = LogRecordRepository.CountByProject(context.Background(), params); err != nil || counts[api] != 1 {
		t.Fatalf("the filters apply to the counts: %v %v", counts, err)
	}
}
