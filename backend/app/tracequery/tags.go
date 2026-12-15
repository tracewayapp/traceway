package tracequery

import (
	"cmp"
	"context"
	"errors"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
)

// The tag endpoints answer from a sample, not an index: the newest spans of each
// of tagSlices slices of the range.
const (
	tagSlices        = 8
	tagSpansPerSlice = 500
	// MaxTagValues bounds the values one tag lists.
	MaxTagValues = 1_000
)

// The scopes Tempo's tags API lists attributes by.
var TagScopes = []string{"span", "resource", "event", "link", "instrumentation"}

// TagsRequest samples the spans recorded from Start to End, those a query's
// first filter keeps when Query is set.
type TagsRequest struct {
	ProjectId  uuid.UUID
	Start, End time.Time
	Query      *Query
}

func (req TagsRequest) Validate() error {
	if req.Query != nil && (req.Query.Metrics != nil || !req.Query.spanLocal()) {
		return badData(errors.New("tag discovery requires a single span filter without trace-level conditions"))
	}
	return validateRange(req.Start, req.End)
}

func sampleSpans(ctx context.Context, req TagsRequest, fn func(*Span)) error {
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	var predicate shared.TraceQLPredicate
	var filter *filterExpr
	if req.Query != nil {
		predicate = req.Query.predicate()
		filter = req.Query.Pipeline.stages[0].(*spansetStage).e.(*filterExpr)
	}
	width := req.End.Sub(req.Start) / tagSlices
	for i := 0; i < tagSlices; i++ {
		until := req.End.Add(-time.Duration(i) * width)
		after := until.Add(-width).Add(time.Nanosecond)
		if width == 0 || i == tagSlices-1 {
			after = req.Start
		}
		err := telemetry.OtelSpanRepository.StreamTraceQL(ctx, shared.TraceQLSelect{
			ProjectId: req.ProjectId, After: after, Until: until, Where: predicate, Newest: true, Limit: tagSpansPerSlice,
		}, func(row shared.TraceQLSpanRow) error {
			s, err := decodeSpan(row)
			if err != nil {
				return err
			}
			if filter != nil {
				if !s.inScope(req.Query.filters) || !filter.matches(ctx, s) {
					return ctx.Err()
				}
				// The sample owns this decoded span. Keep all matching events
				// and links, excluding unrelated ones on the same span.
				if filter.events {
					s.S.Events = slices.DeleteFunc(s.S.Events, func(e *tracepb.Span_Event) bool {
						return ctx.Err() != nil || !filter.matchContext(ctx, evalContext{span: s, event: e}, false)
					})
				}
				if filter.links {
					s.S.Links = slices.DeleteFunc(s.S.Links, func(l *tracepb.Span_Link) bool {
						return ctx.Err() != nil || !filter.matchContext(ctx, evalContext{span: s, link: l}, false)
					})
				}
			}
			fn(s)
			return ctx.Err()
		})
		if err != nil {
			return storageFailed(ctx, err)
		}
		if width == 0 {
			break
		}
	}
	return nil
}

// Tags lists the attribute names of the sampled spans, by scope.
func Tags(ctx context.Context, req TagsRequest) (map[string][]string, error) {
	if err := req.Validate(); err != nil {
		return nil, err
	}
	found := map[string]map[string]bool{}
	for _, scope := range TagScopes {
		found[scope] = map[string]bool{}
	}
	addAll := func(scope string, attrs []*commonpb.KeyValue) {
		for _, kv := range attrs {
			if len(found[scope]) < MaxTagValues {
				found[scope][kv.Key] = true
			}
		}
	}
	err := sampleSpans(ctx, req, func(s *Span) {
		addAll("span", s.S.GetAttributes())
		addAll("resource", s.Context.GetResource().GetAttributes())
		addAll("instrumentation", s.Scope.GetAttributes())
		for _, e := range s.S.GetEvents() {
			addAll("event", e.GetAttributes())
		}
		for _, l := range s.S.GetLinks() {
			addAll("link", l.GetAttributes())
		}
	})
	if err != nil {
		return nil, err
	}
	out := map[string][]string{}
	for scope, names := range found {
		list := make([]string, 0, len(names))
		for name := range names {
			list = append(list, name)
		}
		slices.Sort(list)
		out[scope] = list
	}
	return out, nil
}

// ParseTag reads a tag name of the tag values API: an intrinsic, a scoped
// attribute (span.http.method), or a name without a scope.
func ParseTag(name string) (Attribute, bool) {
	if len(name) > MaxQueryLength {
		return Attribute{}, false
	}
	if in, ok := bareIntrinsics[name]; ok {
		return Attribute{Name: name, Intrinsic: in, Text: name}, true
	}
	tokens, err := lex(name)
	if err == nil && len(tokens) == 2 && tokens[0].kind == tAttr {
		a, err := (&parser{}).attribute(tokens[0])
		return a, err == nil
	}
	return Attribute{Name: name, Text: "." + name}, name != ""
}

// TagValues lists the values the sampled spans hold for a tag, at most
// MaxTagValues of them.
func TagValues(ctx context.Context, req TagsRequest, a Attribute) ([]Value, error) {
	if err := req.Validate(); err != nil {
		return nil, err
	}
	switch a.Intrinsic {
	case iStatus:
		if req.Query != nil {
			break
		}
		return []Value{{K: KindStatus, I: 2}, {K: KindStatus, I: 1}, {K: KindStatus, I: 0}}, nil
	case iKind:
		if req.Query != nil {
			break
		}
		out := make([]Value, len(kindNames))
		for i := range kindNames {
			out[i] = Value{K: KindSpanKind, I: int64(i)}
		}
		return out, nil
	case iSpanID, iParentID, iTraceID, iDuration, iTraceDuration, iEventTimeSinceStart, iLinkSpanID, iLinkTraceID, iChildCount, iNestedSetLeft, iNestedSetRight, iNestedSetParent:
		// Unique per span, or a measure: nothing worth listing.
		return []Value{}, nil
	}
	values := map[string]Value{}
	add := func(v Value) {
		if v.IsNil() || len(values) >= MaxTagValues {
			return
		}
		if v.K == KindArray {
			for _, item := range v.Arr {
				if len(values) >= MaxTagValues {
					break
				}
				if !item.IsNil() {
					values[item.key()] = item
				}
			}
			return
		}
		values[v.key()] = v
	}
	err := sampleSpans(ctx, req, func(s *Span) {
		c := evalContext{span: s}
		switch {
		case a.Intrinsic == iRootName || a.Intrinsic == iRootService:
			if s.ParentID == "" {
				if a.Intrinsic == iRootName {
					add(String(s.S.GetName()))
				} else {
					add(String(s.ServiceName()))
				}
			}
		case a.event():
			for _, e := range s.S.GetEvents() {
				c.event = e
				add(c.attribute(a))
			}
		case a.link():
			for _, l := range s.S.GetLinks() {
				c.link = l
				add(c.attribute(a))
			}
		case a.Scope == "" && a.Intrinsic == notIntrinsic:
			if v, ok := findAttribute(s.S.GetAttributes(), a.Name); ok {
				add(v)
			}
			if v, ok := s.resourceAttribute(a.Name); ok {
				add(v)
			}
		default:
			add(c.attribute(a))
		}
	})
	if err != nil {
		return nil, err
	}
	out := make([]Value, 0, len(values))
	for _, v := range values {
		out = append(out, v)
	}
	slices.SortFunc(out, func(x, y Value) int {
		if x.K != y.K {
			return int(x.K) - int(y.K)
		}
		if x.K == KindBool || x.K == KindArray {
			return cmp.Compare(x.key(), y.key())
		}
		if x.K == KindFloat {
			return cmp.Compare(x.F, y.F)
		}
		return compareValues(x, y)
	})
	return out, nil
}

func compareValues(x, y Value) int {
	if compare("<", x, y, nil) {
		return -1
	}
	if compare(">", x, y, nil) {
		return 1
	}
	return 0
}
