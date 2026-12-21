package tracequery

import (
	"context"
	"encoding/hex"
	"fmt"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	resourcepb "go.opentelemetry.io/proto/otlp/resource/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
	"google.golang.org/protobuf/proto"
)

func describePredicate(p shared.TraceQLPredicate) string {
	switch {
	case p.Leaf != nil:
		return fmt.Sprintf("%s%s%v", p.Leaf.Field, p.Leaf.Op, p.Leaf.Value)
	case len(p.And) > 0 || len(p.Or) > 0:
		name, parts := "and", p.And
		if len(p.Or) > 0 {
			name, parts = "or", p.Or
		}
		var out []string
		for _, part := range parts {
			out = append(out, describePredicate(part))
		}
		return name + "(" + strings.Join(out, ",") + ")"
	}
	return "true"
}

func str(k, v string) *commonpb.KeyValue {
	return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: v}}}
}

func num(k string, v int64) *commonpb.KeyValue {
	return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_IntValue{IntValue: v}}}
}

// testSpan describes a span of a test trace; parent is the index of its parent
// in the trace, -1 for the root.
type testSpan struct {
	name     string
	service  string
	parent   int
	startMs  int64
	durMs    int64
	status   tracepb.Status_StatusCode
	kind     tracepb.Span_SpanKind
	attrs    []*commonpb.KeyValue
	events   []*tracepb.Span_Event
	links    []*tracepb.Span_Link
	resource []*commonpb.KeyValue
}

func spanID(trace, i int) []byte {
	id, _ := hex.DecodeString(fmt.Sprintf("%08x%08x", trace+1, i+1))
	return id
}

func traceID(trace int) []byte {
	id, _ := hex.DecodeString(fmt.Sprintf("%032x", trace+1))
	return id
}

// buildOTLP returns the stored payloads of a test trace, as the span table
// keeps them: one ResourceSpans per span.
func buildOTLP(trace int, baseNs uint64, spans []testSpan) []*tracepb.ResourceSpans {
	var out []*tracepb.ResourceSpans
	for i, s := range spans {
		span := &tracepb.Span{
			TraceId: traceID(trace), SpanId: spanID(trace, i), Name: s.name, Kind: s.kind,
			StartTimeUnixNano: baseNs + uint64(s.startMs)*1e6, EndTimeUnixNano: baseNs + uint64(s.startMs+s.durMs)*1e6,
			Attributes: s.attrs, Events: s.events, Links: s.links,
		}
		if s.status != 0 {
			span.Status = &tracepb.Status{Code: s.status}
		}
		if s.parent >= 0 {
			span.ParentSpanId = spanID(trace, s.parent)
		}
		resource := append([]*commonpb.KeyValue{str("service.name", s.service)}, s.resource...)
		out = append(out, &tracepb.ResourceSpans{
			Resource:   &resourcepb.Resource{Attributes: resource},
			ScopeSpans: []*tracepb.ScopeSpans{{Scope: &commonpb.InstrumentationScope{Name: "test"}, Spans: []*tracepb.Span{span}}},
		})
	}
	return out
}

// memoryTrace builds a Trace as the engine would from stored rows.
func memoryTrace(trace int, spans []testSpan) *Trace {
	b := &traceBuilder{id: hex.EncodeToString(traceID(trace))}
	for _, rs := range buildOTLP(trace, 1_700_000_000_000_000_000, spans) {
		payload, _ := proto.Marshal(rs)
		s := rs.ScopeSpans[0].Spans[0]
		b.add(shared.TraceQLSpanRow{TraceId: b.id, SpanId: hex.EncodeToString(s.SpanId), ParentSpanId: hex.EncodeToString(s.ParentSpanId), Payload: payload})
	}
	t, err := b.build(context.Background(), nil)
	if err != nil {
		panic(err)
	}
	return t
}
