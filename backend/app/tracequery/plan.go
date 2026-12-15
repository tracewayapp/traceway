package tracequery

import (
	"maps"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// Span attributes whose stored copy differs from the payload, so SQL cannot
// test them.
var unstoredAttributes = map[string]bool{
	shared.DebugIdsAttribute:  true,
	shared.SessionIdAttribute: true,
	"exception.stacktrace":    true,
}

// predicate is a condition every span the query selects first must meet, for
// SQL to find the traces that may match. Only a trace that holds such a span can
// come through the pipeline, since every spanset is drawn from its first stage.
func (q *Query) predicate() shared.TraceQLPredicate {
	p := q.Pipeline.predicate()
	if name, ok := q.filters["server_name"]; ok {
		service := shared.TraceQLPredicate{Leaf: &shared.TraceQLCondition{Field: shared.TraceQLService, Op: "=", Value: name}}
		if p.IsTrue() {
			return service
		}
		return shared.TraceQLPredicate{And: []shared.TraceQLPredicate{service, p}}
	}
	return p
}

func (p *Pipeline) predicate() shared.TraceQLPredicate {
	if s, ok := p.stages[0].(*spansetStage); ok {
		return spansetPredicate(s.e)
	}
	return shared.TraceQLPredicate{}
}

func spansetPredicate(e spansetExpr) shared.TraceQLPredicate {
	switch e := e.(type) {
	case *filterExpr:
		return fieldPredicate(e.cond)
	case *pipelineExpr:
		return e.p.predicate()
	case *spansetOp:
		// Only the returned span has to be in the requested time range.
		// A required partner can fall outside it, on either side of a union.
		r := spansetPredicate(e.r)
		switch e.op {
		case "||", "&&", "&>", "&>>", "&<", "&<<", "&~":
			return or(spansetPredicate(e.l), r)
		}
		return r
	}
	return shared.TraceQLPredicate{}
}

func or(l, r shared.TraceQLPredicate) shared.TraceQLPredicate {
	if l.IsTrue() || r.IsTrue() {
		return shared.TraceQLPredicate{}
	}
	return shared.TraceQLPredicate{Or: []shared.TraceQLPredicate{l, r}}
}

func fieldPredicate(e expr) shared.TraceQLPredicate {
	b, ok := e.(*binaryExpr)
	if !ok {
		return shared.TraceQLPredicate{}
	}
	switch b.op {
	case "&&":
		var parts []shared.TraceQLPredicate
		for _, part := range []shared.TraceQLPredicate{fieldPredicate(b.l), fieldPredicate(b.r)} {
			if !part.IsTrue() {
				parts = append(parts, part)
			}
		}
		switch len(parts) {
		case 0:
			return shared.TraceQLPredicate{}
		case 1:
			return parts[0]
		}
		return shared.TraceQLPredicate{And: parts}
	case "||":
		return or(fieldPredicate(b.l), fieldPredicate(b.r))
	}
	op := b.op
	a, aok := b.l.(*attrExpr)
	s, sok := b.r.(*staticExpr)
	if !aok || !sok {
		a, aok = b.r.(*attrExpr)
		s, sok = b.l.(*staticExpr)
		op = mirror(op)
	}
	if !aok || !sok {
		return shared.TraceQLPredicate{}
	}
	if c := leafCondition(a.a, op, s.v); c != nil {
		return shared.TraceQLPredicate{Leaf: c}
	}
	return shared.TraceQLPredicate{}
}

func leafCondition(a Attribute, op string, v Value) *shared.TraceQLCondition {
	equality := op == "=" || op == "!="
	switch {
	case a.Intrinsic == iName && equality && v.K == KindString:
		return &shared.TraceQLCondition{Field: shared.TraceQLName, Op: op, Value: v.S}
	case a.Intrinsic == iStatus && equality && v.K == KindStatus:
		return &shared.TraceQLCondition{Field: shared.TraceQLStatus, Op: op, Value: v.I}
	case a.Intrinsic == iKind && equality && v.K == KindSpanKind:
		return &shared.TraceQLCondition{Field: shared.TraceQLKind, Op: op, Value: v.I}
	case a.Intrinsic == iDuration && v.K == KindDuration && op != "=~" && op != "!~":
		return &shared.TraceQLCondition{Field: shared.TraceQLDuration, Op: op, Value: v.I}
	case a.Intrinsic == iTraceID && op == "=" && v.K == KindString:
		return &shared.TraceQLCondition{Field: shared.TraceQLTraceId, Op: op, Value: shared.NormalizeTraceId(v.S)}
	case a.Intrinsic != notIntrinsic:
		return nil
	case a.Scope == "resource" && a.Name == "service.name" && equality && v.K == KindString:
		return &shared.TraceQLCondition{Field: shared.TraceQLService, Op: op, Value: v.S}
	case a.Scope == "span" && op == "=" && !unstoredAttributes[a.Name] && !strings.ContainsAny(a.Name, "\x00\"\\"):
		switch {
		case v.K == KindString:
			return &shared.TraceQLCondition{Field: shared.TraceQLAttribute, Key: a.Name, Op: op, Value: v.S}
		case v.K == KindInt && v.I > -1e15 && v.I < 1e15:
			// An integer, or a float with the same value, is stored as its digits.
			return &shared.TraceQLCondition{Field: shared.TraceQLAttribute, Key: a.Name, Op: op, Value: v.I}
		}
	}
	return nil
}

// spanLocal reports whether every value the query reads belongs to the span
// itself, so that it can be answered from the matching spans alone, without
// reading their traces.
func (q *Query) spanLocal() bool {
	if len(q.Pipeline.stages) != 1 {
		return false
	}
	s, ok := q.Pipeline.stages[0].(*spansetStage)
	if !ok {
		return false
	}
	f, ok := s.e.(*filterExpr)
	if !ok {
		return false
	}
	local := true
	check := func(a Attribute) {
		if a.traceLevel() {
			local = false
		}
	}
	walkAttributes(f.cond, check)
	if q.Metrics != nil {
		if q.Metrics.Attr != nil {
			check(*q.Metrics.Attr)
		}
		for _, a := range q.Metrics.By {
			check(a)
		}
		if q.Metrics.Selection != nil {
			walkAttributes(q.Metrics.Selection.cond, check)
		}
	}
	return local
}

// WithTagFilters scopes the spans before trace construction so that even
// trace-level attributes and tree relations stay within the dashboard filters.
func (q *Query) WithTagFilters(filters map[string]string) *Query {
	if len(filters) == 0 {
		return q
	}
	out := *q
	out.filters = maps.Clone(filters)
	return &out
}

// ResultAttributes are the attributes a search shows for each matching span:
// those the query's filters and select() read.
func (q *Query) ResultAttributes() []Attribute {
	var out []Attribute
	seen := map[string]bool{}
	add := func(a Attribute) {
		if a.Intrinsic == iName || a.Intrinsic == iDuration || seen[a.Text] {
			return
		}
		seen[a.Text] = true
		out = append(out, a)
	}
	var walkSpanset func(spansetExpr)
	var walkPipeline func(*Pipeline)
	walkSpanset = func(e spansetExpr) {
		switch e := e.(type) {
		case *filterExpr:
			walkAttributes(e.cond, add)
		case *pipelineExpr:
			walkPipeline(e.p)
		case *spansetOp:
			walkSpanset(e.l)
			walkSpanset(e.r)
		}
	}
	walkPipeline = func(p *Pipeline) {
		for _, s := range p.stages {
			switch s := s.(type) {
			case *spansetStage:
				walkSpanset(s.e)
			case *selectStage:
				for _, a := range s.attrs {
					add(a)
				}
			}
		}
	}
	walkPipeline(q.Pipeline)
	return out
}

// Value reads an attribute of a span, as a filter does.
func (a Attribute) Value(s *Span) Value {
	return evalContext{span: s, event: s.matchedEvent, link: s.matchedLink}.attribute(a)
}
