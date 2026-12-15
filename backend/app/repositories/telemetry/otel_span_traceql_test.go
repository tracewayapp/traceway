package telemetry

import (
	"context"
	"encoding/hex"
	"fmt"
	"math"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	resourcepb "go.opentelemetry.io/proto/otlp/resource/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
	"google.golang.org/protobuf/proto"
)

// The TraceQL reads must agree on every backend: tracequery checks every span
// again, but a condition that drops a span the query wants loses it for good.
func TestOtelSpanRepository_TraceQL(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	// Recent, or ClickHouse's TTL drops the rows.
	base := time.Now().UTC().Truncate(time.Minute).Add(-time.Hour)
	attr := func(k string, v any) *commonpb.KeyValue {
		switch v := v.(type) {
		case int:
			return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_IntValue{IntValue: int64(v)}}}
		case float64:
			return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_DoubleValue{DoubleValue: v}}}
		case []string:
			var items []*commonpb.AnyValue
			for _, s := range v {
				items = append(items, &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: s}})
			}
			return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_ArrayValue{ArrayValue: &commonpb.ArrayValue{Values: items}}}}
		}
		return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: v.(string)}}}
	}
	type spec struct {
		trace, span int
		name, svc   string
		offset, dur time.Duration
		kind        tracepb.Span_SpanKind
		status      tracepb.Status_StatusCode
		attrs       []*commonpb.KeyValue
	}
	specs := []spec{
		{1, 1, "GET /a", "api", 0, 100 * time.Millisecond, tracepb.Span_SPAN_KIND_SERVER, 0, []*commonpb.KeyValue{attr("http.status_code", 200)}},
		{1, 2, "SELECT", "api", time.Second, 2 * time.Second, tracepb.Span_SPAN_KIND_CLIENT, tracepb.Status_STATUS_CODE_ERROR, []*commonpb.KeyValue{attr("db.system", "postgresql")}},
		{2, 1, "GET /b", "web", 2 * time.Minute, time.Millisecond, tracepb.Span_SPAN_KIND_SERVER, 0, []*commonpb.KeyValue{attr("http.status_code", 500.0), attr("zero", math.Copysign(0, -1)), attr("tags", []string{"x", "y"})}},
		{3, 1, "job", "worker", 4 * time.Minute, time.Second, tracepb.Span_SPAN_KIND_CONSUMER, tracepb.Status_STATUS_CODE_OK, nil},
		// The other end of trace 1, recorded a day later: read with the trace,
		// never matched on its own.
		{1, 3, "late", "api", 20 * time.Hour, time.Millisecond, tracepb.Span_SPAN_KIND_INTERNAL, 0, nil},
	}
	var rows []models.OtelSpan
	for _, s := range specs {
		traceId, spanId := fmt.Sprintf("%032x", s.trace), fmt.Sprintf("%016x", s.span)
		tid, _ := hex.DecodeString(traceId)
		sid, _ := hex.DecodeString(spanId)
		start := base.Add(s.offset)
		span := &tracepb.Span{TraceId: tid, SpanId: sid, Name: s.name, Kind: s.kind, Attributes: s.attrs,
			StartTimeUnixNano: uint64(start.UnixNano()), EndTimeUnixNano: uint64(start.Add(s.dur).UnixNano())}
		if s.status != 0 {
			span.Status = &tracepb.Status{Code: s.status}
		}
		context := &tracepb.ResourceSpans{Resource: &resourcepb.Resource{Attributes: []*commonpb.KeyValue{attr("service.name", s.svc)}},
			ScopeSpans: []*tracepb.ScopeSpans{{Scope: &commonpb.InstrumentationScope{Name: "test"}}}}
		rows = append(rows, models.OtelSpan{OTLP: span, Context: context, Span: models.Span{ProjectId: projectId, TraceId: traceId, SpanId: spanId,
			Name: s.name, StartTime: start, RecordedAt: start, Duration: s.dur, SpanKind: int32(s.kind), StatusCode: int32(s.status), ServiceName: s.svc, ScopeName: "test"}})
	}
	other := rows[0]
	other.ProjectId = uuid.New()
	if _, err := OtelSpanRepository.InsertAsync(ctx, append(rows, other)); err != nil {
		t.Fatal(err)
	}

	leaf := func(field, key, op string, value any) shared.TraceQLPredicate {
		return shared.TraceQLPredicate{Leaf: &shared.TraceQLCondition{Field: field, Key: key, Op: op, Value: value}}
	}
	sel := func(where shared.TraceQLPredicate) shared.TraceQLSelect {
		return shared.TraceQLSelect{ProjectId: projectId, After: base.Add(-time.Minute), Until: base.Add(10 * time.Minute), Where: where}
	}
	names := func(s shared.TraceQLSelect) string {
		t.Helper()
		var out []string
		if err := OtelSpanRepository.StreamTraceQL(ctx, s, func(row shared.TraceQLSpanRow) error {
			if len(row.Payload) == 0 || len(row.Version) == 0 {
				t.Errorf("span %s has no payload or version", row.SpanId)
			}
			var rs tracepb.ResourceSpans
			if err := proto.Unmarshal(row.Payload, &rs); err != nil {
				t.Fatal(err)
			}
			out = append(out, rs.ScopeSpans[0].Spans[0].Name)
			return nil
		}); err != nil {
			t.Fatal(err)
		}
		if !s.Newest {
			slices.Sort(out)
		}
		return strings.Join(out, ",")
	}

	for _, c := range []struct {
		name  string
		where shared.TraceQLPredicate
		want  string
	}{
		{"all", shared.TraceQLPredicate{}, "GET /a,GET /b,SELECT,job"},
		{"name", leaf(shared.TraceQLName, "", "=", "SELECT"), "SELECT"},
		{"name !=", leaf(shared.TraceQLName, "", "!=", "SELECT"), "GET /a,GET /b,job"},
		{"service", leaf(shared.TraceQLService, "", "=", "web"), "GET /b"},
		{"status", leaf(shared.TraceQLStatus, "", "=", int64(2)), "SELECT"},
		{"kind", leaf(shared.TraceQLKind, "", "!=", int64(2)), "SELECT,job"},
		{"duration", leaf(shared.TraceQLDuration, "", ">=", int64(time.Second)), "SELECT,job"},
		{"trace", leaf(shared.TraceQLTraceId, "", "=", fmt.Sprintf("%032x", 2)), "GET /b"},
		{"string attribute", leaf(shared.TraceQLAttribute, "db.system", "=", "postgresql"), "SELECT"},
		{"int attribute", leaf(shared.TraceQLAttribute, "http.status_code", "=", int64(200)), "GET /a"},
		// A float with an integer's value is stored as its digits; an array is
		// always kept, since one of its elements may match.
		{"float attribute", leaf(shared.TraceQLAttribute, "http.status_code", "=", int64(500)), "GET /b"},
		{"negative zero", leaf(shared.TraceQLAttribute, "zero", "=", int64(0)), "GET /b"},
		{"array attribute", leaf(shared.TraceQLAttribute, "tags", "=", "x"), "GET /b"},
		{"and", shared.TraceQLPredicate{And: []shared.TraceQLPredicate{leaf(shared.TraceQLService, "", "=", "api"), leaf(shared.TraceQLKind, "", "=", int64(3))}}, "SELECT"},
		{"or", shared.TraceQLPredicate{Or: []shared.TraceQLPredicate{leaf(shared.TraceQLService, "", "=", "worker"), leaf(shared.TraceQLStatus, "", "=", int64(2))}}, "SELECT,job"},
	} {
		if got := names(sel(c.where)); got != c.want {
			t.Errorf("%s: %s, want %s", c.name, got, c.want)
		}
	}

	whole := sel(leaf(shared.TraceQLStatus, "", "=", int64(2)))
	whole.WholeTraces, whole.Margin = true, 24*time.Hour
	if got := names(whole); got != "GET /a,SELECT,late" {
		t.Errorf("whole traces: %s", got)
	}
	byId := sel(shared.TraceQLPredicate{})
	byId.TraceIds, byId.Margin = []string{fmt.Sprintf("%032x", 1), fmt.Sprintf("%032x", 3)}, 24*time.Hour
	if got := names(byId); got != "GET /a,SELECT,job,late" {
		t.Errorf("by id: %s", got)
	}
	byId.Margin = 0
	if got := names(byId); got != "GET /a,SELECT,job" {
		t.Errorf("by id without margin: %s", got)
	}
	newest := sel(shared.TraceQLPredicate{})
	newest.Newest, newest.Limit = true, 2
	if got := names(newest); got != "job,GET /b" {
		t.Errorf("newest: %s", got)
	}

	ids, err := OtelSpanRepository.TraceQLTraceIds(ctx, sel(leaf(shared.TraceQLKind, "", "!=", int64(5))))
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(ids, ","); got != fmt.Sprintf("%032x,%032x", 2, 1) {
		t.Errorf("trace ids in descending order: %s", got)
	}
	retry := rows[1]
	retry.OTLP = proto.CloneOf(retry.OTLP)
	retry.OTLP.Status = nil
	retry.StatusCode = 0
	retry.Duration += time.Second
	retry.OTLP.EndTimeUnixNano += uint64(time.Second)
	if _, err := OtelSpanRepository.InsertAsync(ctx, []models.OtelSpan{retry}); err != nil {
		t.Fatal(err)
	}
	for _, newest := range []bool{false, true} {
		selected := sel(leaf(shared.TraceQLStatus, "", "=", int64(2)))
		selected.Newest = newest
		if got := names(selected); got != "" {
			t.Errorf("obsolete retry matched: %q", got)
		}
	}
	moved := rows[0]
	moved.OTLP = proto.CloneOf(moved.OTLP)
	moved.StartTime = base.Add(11 * time.Minute)
	moved.RecordedAt = moved.StartTime
	moved.Duration += time.Second
	moved.OTLP.StartTimeUnixNano = uint64(moved.StartTime.UnixNano())
	moved.OTLP.EndTimeUnixNano = uint64(moved.StartTime.Add(moved.Duration).UnixNano())
	if _, err := OtelSpanRepository.InsertAsync(ctx, []models.OtelSpan{moved}); err != nil {
		t.Fatal(err)
	}
	local := sel(leaf(shared.TraceQLName, "", "=", "GET /a"))
	local.Margin = time.Hour
	if got := names(local); got != "" {
		t.Errorf("winning retry moved out of range: %q", got)
	}
	local.Margin = time.Second
	if got := names(local); got != "GET /a" {
		t.Errorf("retry beyond the read window affected the result: %q", got)
	}
	exact := sel(shared.TraceQLPredicate{})
	exact.After = base.Add(time.Nanosecond)
	exact.Until = base.Add(time.Second - time.Nanosecond)
	if ids, err := OtelSpanRepository.TraceQLTraceIds(ctx, exact); err != nil || len(ids) > 0 {
		t.Fatalf("subsecond bounds: %v %v", ids, err)
	}

	page := sel(shared.TraceQLPredicate{})
	page.Limit = 1
	ids, err = OtelSpanRepository.TraceQLTraceIds(ctx, page)
	if err != nil || len(ids) != 1 || ids[0] != rows[3].TraceId {
		t.Fatalf("first page: %v %v", ids, err)
	}
	page.BeforeTraceID = ids[0]
	// A delayed span makes the oldest trace the newest by span time.
	late := rows[4]
	late.OTLP = proto.CloneOf(late.OTLP)
	late.StartTime = base.Add(6 * time.Minute)
	late.RecordedAt = late.StartTime
	late.OTLP.StartTimeUnixNano = uint64(late.StartTime.UnixNano())
	late.OTLP.EndTimeUnixNano = uint64(late.StartTime.Add(late.Duration).UnixNano())
	if _, err := OtelSpanRepository.InsertAsync(ctx, []models.OtelSpan{late}); err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{rows[2].TraceId, rows[0].TraceId} {
		ids, err = OtelSpanRepository.TraceQLTraceIds(ctx, page)
		if err != nil || len(ids) != 1 || ids[0] != want {
			t.Fatalf("page after %s: %v %v, want %s", page.BeforeTraceID, ids, err, want)
		}
		page.BeforeTraceID = ids[0]
	}
}
