package tracequery

import (
	"cmp"
	"context"
	"encoding/hex"
	"math/big"
	"slices"
	"time"

	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
)

// evalContext is the span an expression is evaluated on, with the event or link
// an event or link value is read from.
type evalContext struct {
	span  *Span
	event *tracepb.Span_Event
	link  *tracepb.Span_Link
}

func findAttribute(attrs []*commonpb.KeyValue, key string) (Value, bool) {
	// Match the last value kept in the indexed span_attributes map.
	for _, kv := range slices.Backward(attrs) {
		if kv.Key == key {
			return fromAnyValue(kv.Value), true
		}
	}
	return nilValue, false
}

func (c evalContext) attribute(a Attribute) Value {
	s := c.span
	if a.Intrinsic != notIntrinsic {
		return c.intrinsic(a.Intrinsic)
	}
	switch a.Scope {
	case "span":
		v, _ := findAttribute(s.S.GetAttributes(), a.Name)
		return v
	case "resource":
		v, _ := s.resourceAttribute(a.Name)
		return v
	case "event":
		v, _ := findAttribute(c.event.GetAttributes(), a.Name)
		return v
	case "link":
		v, _ := findAttribute(c.link.GetAttributes(), a.Name)
		return v
	case "instrumentation":
		v, _ := findAttribute(s.Scope.GetAttributes(), a.Name)
		return v
	}
	if v, ok := findAttribute(s.S.GetAttributes(), a.Name); ok {
		return v
	}
	v, _ := s.resourceAttribute(a.Name)
	return v
}

func (c evalContext) intrinsic(in intrinsic) Value {
	s := c.span
	switch in {
	case iName:
		return String(s.S.GetName())
	case iStatus:
		return Value{K: KindStatus, I: int64(s.S.GetStatus().GetCode())}
	case iStatusMessage:
		return String(s.S.GetStatus().GetMessage())
	case iKind:
		return Value{K: KindSpanKind, I: int64(s.S.GetKind())}
	case iDuration:
		return Value{K: KindDuration, I: s.Duration()}
	case iSpanID:
		return String(s.ID)
	case iParentID:
		return String(s.ParentID)
	case iChildCount:
		return Int(int64(s.children))
	case iTraceID:
		return String(hex.EncodeToString(s.S.GetTraceId()))
	case iTraceDuration:
		if s.trace == nil {
			return nilValue
		}
		return Value{K: KindDuration, I: s.trace.Duration()}
	case iRootName:
		if s.trace == nil || s.trace.Root == nil {
			return nilValue
		}
		return String(s.trace.RootName())
	case iRootService:
		if s.trace == nil || s.trace.Root == nil {
			return nilValue
		}
		return String(s.trace.RootService())
	case iEventName:
		if c.event == nil {
			return nilValue
		}
		return String(c.event.GetName())
	case iEventTimeSinceStart:
		if c.event == nil {
			return nilValue
		}
		return Duration(time.Duration(int64(c.event.GetTimeUnixNano()) - int64(s.Start())))
	case iLinkTraceID:
		if c.link == nil {
			return nilValue
		}
		return String(hex.EncodeToString(c.link.GetTraceId()))
	case iLinkSpanID:
		if c.link == nil {
			return nilValue
		}
		return String(hex.EncodeToString(c.link.GetSpanId()))
	case iNestedSetLeft:
		return Int(int64(s.left))
	case iNestedSetRight:
		return Int(int64(s.right))
	case iNestedSetParent:
		if s.parent == nil {
			return Int(-1)
		}
		return Int(int64(s.parent.left))
	case iScopeName:
		return String(s.Scope.GetName())
	case iScopeVersion:
		return String(s.Scope.GetVersion())
	}
	return nilValue
}

func (c evalContext) eval(e expr) Value {
	switch e := e.(type) {
	case *staticExpr:
		return e.v
	case *attrExpr:
		return c.attribute(e.a)
	case *unaryExpr:
		v := c.eval(e.e)
		if e.op == "!" {
			if v.K != KindBool {
				return nilValue
			}
			return Bool(!v.B)
		}
		return arithmetic("*", v, Int(-1))
	case *binaryExpr:
		switch e.op {
		case "&&":
			l := c.eval(e.l)
			if l.K != KindBool || !l.B {
				return Bool(false)
			}
			r := c.eval(e.r)
			return Bool(r.K == KindBool && r.B)
		case "||":
			l := c.eval(e.l)
			if l.K == KindBool && l.B {
				return Bool(true)
			}
			r := c.eval(e.r)
			return Bool(r.K == KindBool && r.B)
		}
		l, r := c.eval(e.l), c.eval(e.r)
		if comparisonOps[e.op] {
			if r.IsNil() && (e.op == "=" || e.op == "!=") {
				if _, static := e.r.(*staticExpr); static {
					return Bool(l.IsNil() == (e.op == "="))
				}
			}
			if l.IsNil() && (e.op == "=" || e.op == "!=") {
				if _, static := e.l.(*staticExpr); static {
					return Bool(r.IsNil() == (e.op == "="))
				}
			}
			if l.K != KindArray && r.K == KindArray && e.op != "=~" && e.op != "!~" {
				return Bool(compare(mirror(e.op), r, l, e.re))
			}
			return Bool(compare(e.op, l, r, e.re))
		}
		return arithmetic(e.op, l, r)
	}
	return nilValue
}

// mirror is the operator with its operands swapped.
func mirror(op string) string {
	switch op {
	case "<":
		return ">"
	case "<=":
		return ">="
	case ">":
		return "<"
	case ">=":
		return "<="
	}
	return op
}

// matches checks a filter's condition on a span: on any of its events, or links,
// when the condition reads them.
func (f *filterExpr) matches(ctx context.Context, s *Span) bool {
	return f.matchContext(ctx, evalContext{span: s}, true)
}

// A tag lookup can fix one event or link and still needs to check the other
// scope. Only search projections need to remember the first matching pair.
func (f *filterExpr) matchContext(ctx context.Context, c evalContext, remember bool) bool {
	if f.cond == nil {
		return true
	}
	s := c.span
	check := func(candidate evalContext) bool {
		v := candidate.eval(f.cond)
		if v.K != KindBool || !v.B {
			return false
		}
		if remember {
			if candidate.event != nil {
				s.matchedEvent = candidate.event
			}
			if candidate.link != nil {
				s.matchedLink = candidate.link
			}
		}
		return true
	}
	withLinks := func(c evalContext) bool {
		if c.link != nil || !f.links || len(s.S.GetLinks()) == 0 {
			return check(c)
		}
		for _, l := range s.S.GetLinks() {
			if ctx.Err() != nil {
				return false
			}
			c.link = l
			if check(c) {
				return true
			}
		}
		return false
	}
	if c.event != nil || !f.events || len(s.S.GetEvents()) == 0 {
		return withLinks(c)
	}
	for _, e := range s.S.GetEvents() {
		if ctx.Err() != nil {
			return false
		}
		c.event = e
		if withLinks(c) {
			return true
		}
	}
	return false
}

// Spanset is spans of one trace that a query selected together, with the
// values of the by() stages that grouped them.
type Spanset struct {
	Spans  []*Span
	Groups []GroupValue
}

type GroupValue struct {
	Text  string
	Value Value
}

// evalPipeline runs the pipeline over a trace's spans, returning the spansets
// that came through every stage.
func (p *Pipeline) eval(ctx context.Context, input []Spanset) []Spanset {
	sets := input
	for _, s := range p.stages {
		if len(sets) == 0 || ctx.Err() != nil {
			return nil
		}
		sets = evalStage(ctx, s, sets)
	}
	return sets
}

func evalStage(ctx context.Context, s stage, sets []Spanset) []Spanset {
	var out []Spanset
	switch s := s.(type) {
	case *spansetStage:
		for _, set := range sets {
			if spans := evalSpanset(ctx, s.e, set); len(spans) > 0 {
				out = append(out, Spanset{Spans: spans, Groups: set.Groups})
			}
		}
	case *scalarFilter:
		for _, set := range sets {
			l, r := evalScalar(ctx, s.l, set), evalScalar(ctx, s.r, set)
			if compare(s.op, l, r, nil) {
				out = append(out, set)
			}
		}
	case *groupStage:
		for _, set := range sets {
			index := map[string]int{}
			for _, span := range set.Spans {
				if ctx.Err() != nil {
					return nil
				}
				v := evalContext{span: span, event: span.matchedEvent, link: span.matchedLink}.eval(s.e)
				k := v.key()
				i, ok := index[k]
				if !ok {
					i = len(out)
					index[k] = i
					groups := append(append([]GroupValue{}, set.Groups...), GroupValue{Text: s.text, Value: v})
					out = append(out, Spanset{Groups: groups})
				}
				out[i].Spans = append(out[i].Spans, span)
			}
		}
	case *selectStage:
		return sets
	case *coalesceStage:
		var all [][]*Span
		for _, set := range sets {
			all = append(all, set.Spans)
		}
		return []Spanset{{Spans: union(all...)}}
	}
	return out
}

func evalScalar(ctx context.Context, e expr, set Spanset) Value {
	switch e := e.(type) {
	case *aggregateExpr:
		if e.fn == "count" {
			return Int(int64(len(set.Spans)))
		}
		var result Value
		var sum float64
		var integerSum big.Int
		n := 0
		for _, span := range set.Spans {
			if ctx.Err() != nil {
				return nilValue
			}
			v := evalContext{span: span, event: span.matchedEvent, link: span.matchedLink}.eval(e.e)
			if !v.numeric() {
				continue
			}
			n++
			switch e.fn {
			case "min":
				if result.IsNil() || compare("<", v, result, nil) {
					result = v
				}
			case "max":
				if result.IsNil() || compare(">", v, result, nil) {
					result = v
				}
			default:
				sum += v.float()
				if result.IsNil() {
					result.K = v.K
				} else if result.K != v.K {
					result.K = KindFloat
				}
				if e.fn == "sum" && result.K != KindFloat {
					integerSum.Add(&integerSum, big.NewInt(v.I))
				}
			}
		}
		if n == 0 {
			return nilValue
		}
		switch e.fn {
		case "sum":
			if result.K == KindFloat {
				return Float(sum)
			}
			// Check only the final total so cancellation is order independent.
			if !integerSum.IsInt64() {
				return nilValue
			}
			return Value{K: result.K, I: integerSum.Int64()}
		case "avg":
			return typedNumber(result.K, sum/float64(n))
		}
		return result
	case *staticExpr:
		return e.v
	case *unaryExpr:
		return arithmetic("*", evalScalar(ctx, e.e, set), Int(-1))
	case *binaryExpr:
		return arithmetic(e.op, evalScalar(ctx, e.l, set), evalScalar(ctx, e.r, set))
	}
	return nilValue
}

func typedNumber(k Kind, f float64) Value {
	if k == KindDuration {
		return Duration(time.Duration(f))
	}
	return Float(f)
}

// evalSpanset evaluates a spanset expression on the spans of one input spanset.
func evalSpanset(ctx context.Context, e spansetExpr, set Spanset) []*Span {
	switch e := e.(type) {
	case *filterExpr:
		var out []*Span
		for _, s := range set.Spans {
			if ctx.Err() != nil {
				return nil
			}
			// Each operand owns its bindings until a relation decides which
			// matches survive. The OTLP payload and parent tree stay shared.
			if e.events || e.links {
				bound := *s
				s = &bound
			}
			if e.matches(ctx, s) {
				out = append(out, s)
			}
		}
		return out
	case *pipelineExpr:
		var all [][]*Span
		for _, result := range e.p.eval(ctx, []Spanset{set}) {
			all = append(all, result.Spans)
		}
		return union(all...)
	case *spansetOp:
		l := evalSpanset(ctx, e.l, set)
		r := evalSpanset(ctx, e.r, set)
		switch e.op {
		case "&&":
			if len(l) == 0 || len(r) == 0 {
				return nil
			}
			return union(l, r)
		case "||":
			return union(l, r)
		}
		return structural(ctx, e.op, l, r)
	}
	return nil
}

// union merges span lists of one trace, in the trace's order, without repeats.
// The position in the trace identifies a span across operand-local bindings.
func union(lists ...[]*Span) []*Span {
	if len(lists) == 1 {
		return lists[0]
	}
	index := map[int]int{}
	var out []*Span
	for _, list := range lists {
		for _, s := range list {
			i, seen := index[s.order]
			if !seen {
				index[s.order] = len(out)
				out = append(out, s)
				continue
			}
			// A span retained on both sides may bind a different scope on
			// each side. Keep the first retained match for each scope.
			prev := out[i]
			event := cmp.Or(prev.matchedEvent, s.matchedEvent)
			link := cmp.Or(prev.matchedLink, s.matchedLink)
			if event != prev.matchedEvent || link != prev.matchedLink {
				merged := *prev
				merged.matchedEvent, merged.matchedLink = event, link
				out[i] = &merged
			}
		}
	}
	sortByOrder(out)
	return out
}

func sortByOrder(spans []*Span) {
	slices.SortFunc(spans, func(a, b *Span) int { return a.order - b.order })
}

// structural relates the spans of l and r through the trace's tree. It returns
// the spans of r that stand in the relation to a span of l, those that do not
// for the negated operators, and the spans of both sides that take part in it
// for the & operators.
func structural(ctx context.Context, op string, l, r []*Span) []*Span {
	if len(r) == 0 || (len(l) == 0 && op[0] != '!') {
		return nil
	}
	inL := make(map[int]bool, len(l))
	for _, s := range l {
		inL[s.order] = true
	}
	base := op
	if op[0] == '!' || op[0] == '&' {
		base = op[1:]
	}
	var related func(*Span) bool
	switch base {
	case ">":
		related = func(s *Span) bool { return s.parent != nil && inL[s.parent.order] }
	case ">>":
		related = hasAncestor(ctx, inL)
	case "<":
		parents := map[int]bool{}
		for _, c := range l {
			if c.parent != nil {
				parents[c.parent.order] = true
			}
		}
		related = func(s *Span) bool { return parents[s.order] }
	case "<<":
		related = hasDescendant(ctx, l)
	case "~":
		siblings := map[string]int{}
		for _, c := range l {
			if c.ParentID != "" {
				siblings[c.ParentID]++
			}
		}
		related = func(s *Span) bool {
			n := siblings[s.ParentID]
			if inL[s.order] {
				n--
			}
			return s.ParentID != "" && n > 0
		}
	default:
		return nil
	}
	var matched []*Span
	for _, s := range r {
		if ctx.Err() != nil {
			return nil
		}
		if related(s) != (op[0] == '!') {
			matched = append(matched, s)
		}
	}
	if op[0] != '&' || len(matched) == 0 {
		return matched
	}
	// The spans of l on the other end of a relation with a matched span.
	inMatched := make(map[int]bool, len(matched))
	for _, s := range matched {
		inMatched[s.order] = true
	}
	var partner func(*Span) bool
	switch base {
	case ">":
		parents := map[int]bool{}
		for _, s := range matched {
			parents[s.parent.order] = true
		}
		partner = func(c *Span) bool { return parents[c.order] }
	case ">>":
		partner = hasDescendant(ctx, matched)
	case "<":
		partner = func(c *Span) bool { return c.parent != nil && inMatched[c.parent.order] }
	case "<<":
		partner = hasAncestor(ctx, inMatched)
	case "~":
		siblings := map[string]int{}
		for _, s := range matched {
			siblings[s.ParentID]++
		}
		partner = func(c *Span) bool {
			n := siblings[c.ParentID]
			if inMatched[c.order] {
				n--
			}
			return c.ParentID != "" && n > 0
		}
	}
	var others []*Span
	for _, c := range l {
		if ctx.Err() != nil {
			return nil
		}
		if partner(c) {
			others = append(others, c)
		}
	}
	return union(matched, others)
}

func hasDescendant(ctx context.Context, targets []*Span) func(*Span) bool {
	ancestors := map[int]bool{}
	for _, s := range targets {
		for p := s.parent; p != nil && !ancestors[p.order]; p = p.parent {
			if ctx.Err() != nil {
				return func(*Span) bool { return false }
			}
			ancestors[p.order] = true
		}
	}
	return func(s *Span) bool { return ancestors[s.order] }
}

// Memoize the path in both directions of the descendant operator. A chain
// of n spans must not visit every ancestor separately for each span.
func hasAncestor(ctx context.Context, targets map[int]bool) func(*Span) bool {
	memo := map[int]bool{}
	var path []*Span
	return func(s *Span) bool {
		path = path[:0]
		found := false
		for p := s.parent; p != nil; p = p.parent {
			if ctx.Err() != nil {
				return false
			}
			if targets[p.order] {
				found = true
				break
			}
			if known, ok := memo[p.order]; ok {
				found = known
				break
			}
			path = append(path, p)
		}
		for _, n := range path {
			memo[n.order] = found
		}
		return found
	}
}
