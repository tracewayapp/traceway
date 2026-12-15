package tracequery

import (
	"bytes"
	"context"
	"encoding/hex"
	"fmt"
	"slices"

	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
	"google.golang.org/protobuf/proto"
)

// Span is one stored span, decoded.
type Span struct {
	Context  *tracepb.ResourceSpans
	Scope    *commonpb.InstrumentationScope
	S        *tracepb.Span
	ID       string
	ParentID string
	// Payload is the stored OTLP payload: a ResourceSpans holding this span.
	Payload []byte

	trace        *Trace
	parent       *Span
	children     int
	matchedEvent *tracepb.Span_Event
	matchedLink  *tracepb.Span_Link
	order        int
	// The span's place in the trace as a nested set: a depth-first walk numbers
	// each span on the way in (left) and on the way out (right), so a span's
	// descendants are the spans numbered between its two numbers.
	left, right int
}

func (s *Span) Start() uint64 { return s.S.GetStartTimeUnixNano() }

func (s *Span) Duration() int64 {
	return int64(shared.OtelDuration(s.S.GetStartTimeUnixNano(), s.S.GetEndTimeUnixNano()))
}

func (s *Span) ServiceName() string {
	v, _ := s.resourceAttribute("service.name")
	if v.K == KindString {
		return v.S
	}
	return ""
}

func (s *Span) resourceAttribute(key string) (Value, bool) {
	attrs := s.Context.GetResource().GetAttributes()
	// Ingest takes the first string service.name for the indexed service column.
	if key == "service.name" {
		for _, kv := range attrs {
			if kv.Key == key {
				if v, ok := kv.GetValue().GetValue().(*commonpb.AnyValue_StringValue); ok {
					return String(v.StringValue), true
				}
			}
		}
	}
	return findAttribute(attrs, key)
}

// Trace is the spans of one trace, in the order they start.
type Trace struct {
	ID          string
	Spans       []*Span
	Root        *Span
	Start       uint64
	End         uint64
	payloadSize int64
}

const missingRootService = "<root span not yet received>"

func (t *Trace) RootName() string {
	if t.Root == nil {
		return ""
	}
	return t.Root.S.GetName()
}

func (t *Trace) RootService() string {
	if t.Root == nil {
		return missingRootService
	}
	return t.Root.ServiceName()
}

func (t *Trace) Duration() int64 {
	return int64(shared.OtelDuration(t.Start, t.End))
}

func decodeSpan(row shared.TraceQLSpanRow) (*Span, error) {
	var rs tracepb.ResourceSpans
	if err := proto.Unmarshal(row.Payload, &rs); err != nil {
		return nil, fmt.Errorf("span %s of trace %s: %w", row.SpanId, row.TraceId, err)
	}
	if len(rs.ScopeSpans) != 1 || len(rs.ScopeSpans[0].Spans) != 1 {
		return nil, fmt.Errorf("span %s of trace %s: the stored payload does not hold one span", row.SpanId, row.TraceId)
	}
	scope := rs.ScopeSpans[0]
	s := scope.Spans[0]
	return &Span{Context: &rs, Scope: scope.Scope, S: s, ID: hex.EncodeToString(s.SpanId), ParentID: hex.EncodeToString(s.ParentSpanId), Payload: row.Payload}, nil
}

// traceBuilder collects the rows of one trace, which arrive together, and keeps
// the version of each span every other read shows.
type traceBuilder struct {
	id    string
	rows  map[string]shared.TraceQLSpanRow
	bytes int64
}

func (b *traceBuilder) add(row shared.TraceQLSpanRow) {
	if b.rows == nil {
		b.rows = make(map[string]shared.TraceQLSpanRow)
	}
	if current, ok := b.rows[row.SpanId]; ok {
		if !preferRow(row, current) {
			return
		}
		b.bytes -= int64(len(current.Payload))
	}
	b.bytes += int64(len(row.Payload))
	b.rows[row.SpanId] = row
}

func preferRow(a, b shared.TraceQLSpanRow) bool {
	if a.Duration != b.Duration {
		return a.Duration > b.Duration
	}
	return bytes.Compare(a.Version, b.Version) > 0
}

func (b *traceBuilder) build(ctx context.Context, filters map[string]string) (*Trace, error) {
	t := &Trace{ID: b.id, payloadSize: b.bytes, Spans: make([]*Span, 0, len(b.rows))}
	for _, row := range b.rows {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		s, err := decodeSpan(row)
		if err != nil {
			return nil, err
		}
		if !s.inScope(filters) {
			continue
		}
		s.trace = t
		t.Spans = append(t.Spans, s)
	}
	slices.SortFunc(t.Spans, func(a, b *Span) int {
		if a.Start() != b.Start() {
			if a.Start() < b.Start() {
				return -1
			}
			return 1
		}
		if a.ID < b.ID {
			return -1
		}
		if a.ID > b.ID {
			return 1
		}
		return 0
	})
	byID := make(map[string]*Span, len(t.Spans))
	for i, s := range t.Spans {
		s.order = i
		byID[s.ID] = s
		end := s.S.GetEndTimeUnixNano()
		if i == 0 || s.Start() < t.Start {
			t.Start = s.Start()
		}
		if end > t.End {
			t.End = end
		}
	}
	for _, s := range t.Spans {
		if s.ParentID == "" {
			if t.Root == nil {
				t.Root = s
			}
			continue
		}
		if parent := byID[s.ParentID]; parent != nil && parent != s {
			s.parent = parent
			parent.children++
		}
	}
	// A cycle of parents would never end a walk up the tree: cut it.
	state := make(map[*Span]uint8, len(t.Spans))
	var path []*Span
	for _, s := range t.Spans {
		path = path[:0]
		for p := s; p != nil && state[p] == 0; p = p.parent {
			state[p] = 1
			path = append(path, p)
			if p.parent != nil && state[p.parent] == 1 {
				p.parent.children--
				p.parent = nil
			}
		}
		for _, p := range path {
			state[p] = 2
		}
	}
	numberNestedSet(t)
	return t, nil
}

// numberNestedSet walks the tree from its roots, the children of each span in
// the order they started, counting from 1.
func numberNestedSet(t *Trace) {
	children := make(map[*Span][]*Span, len(t.Spans))
	var roots []*Span
	for _, s := range t.Spans {
		if s.parent == nil {
			roots = append(roots, s)
		} else {
			children[s.parent] = append(children[s.parent], s)
		}
	}
	type frame struct {
		span *Span
		next int
	}
	n := 0
	for _, root := range roots {
		n++
		root.left = n
		stack := []frame{{span: root}}
		for len(stack) > 0 {
			top := &stack[len(stack)-1]
			kids := children[top.span]
			if top.next < len(kids) {
				child := kids[top.next]
				top.next++
				n++
				child.left = n
				stack = append(stack, frame{span: child})
				continue
			}
			n++
			top.span.right = n
			stack = stack[:len(stack)-1]
		}
	}
}

// Restrict the input before building roots, durations and tree relationships.
// A span-level match alone could expose a different tenant's root in a widget.
func (s *Span) inScope(filters map[string]string) bool {
	for name, want := range filters {
		scopes := [][]*commonpb.KeyValue{s.Context.GetResource().GetAttributes(), s.S.GetAttributes()}
		if name == "server_name" {
			name = "service.name"
			scopes = scopes[:1]
		}
		found := false
		for _, attrs := range scopes {
			for _, kv := range attrs {
				if kv.Key != name {
					continue
				}
				// Do not accept byte strings or structured values whose display
				// text happens to equal a signed filter.
				if v, ok := kv.GetValue().GetValue().(*commonpb.AnyValue_StringValue); !ok || v.StringValue != want {
					return false
				}
				found = true
			}
		}
		if !found {
			return false
		}
	}
	return true
}
