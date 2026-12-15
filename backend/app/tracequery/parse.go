package tracequery

import (
	"errors"
	"fmt"
	"math"
	"slices"
	"strings"

	"github.com/prometheus/prometheus/model/labels"
)

var spansetAggregates = map[string]bool{"count": true, "avg": true, "min": true, "max": true, "sum": true}

var metricsFunctions = map[string]bool{
	"rate": true, "count_over_time": true, "min_over_time": true, "max_over_time": true, "avg_over_time": true,
	"sum_over_time": true, "quantile_over_time": true, "histogram_over_time": true, "compare": true,
}

var secondStageFunctions = map[string]bool{"topk": true, "bottomk": true}

var structuralOps = map[string]bool{
	">": true, ">>": true, "<": true, "<<": true, "~": true,
	"!>": true, "!>>": true, "!<": true, "!<<": true, "!~": true,
	"&>": true, "&>>": true, "&<": true, "&<<": true, "&~": true,
}

var comparisonOps = map[string]bool{"=": true, "!=": true, "<": true, "<=": true, ">": true, ">=": true, "=~": true, "!~": true}

var staticKeywords = map[string]Value{
	"true": Bool(true), "false": Bool(false), "nil": nilValue,
	"unset": {K: KindStatus, I: 0}, "ok": {K: KindStatus, I: 1}, "error": {K: KindStatus, I: 2},
	"unspecified": {K: KindSpanKind, I: 0}, "internal": {K: KindSpanKind, I: 1}, "server": {K: KindSpanKind, I: 2},
	"client": {K: KindSpanKind, I: 3}, "producer": {K: KindSpanKind, I: 4}, "consumer": {K: KindSpanKind, I: 5},
}

type parser struct {
	tokens []token
	pos    int
	query  string
}

// Parse parses a TraceQL query.
func Parse(query string) (*Query, error) {
	if len(query) > MaxQueryLength {
		return nil, badData(fmt.Errorf("the query is %d bytes long; a query may be at most %d", len(query), MaxQueryLength))
	}
	tokens, err := lex(query)
	if err != nil {
		return nil, badData(err)
	}
	p := &parser{tokens: tokens, query: query}
	q, err := p.parseQuery()
	if err != nil {
		return nil, badData(err)
	}
	return q, nil
}

func (p *parser) peek() token { return p.tokens[p.pos] }

func (p *parser) peekAt(n int) token {
	if p.pos+n >= len(p.tokens) {
		return p.tokens[len(p.tokens)-1]
	}
	return p.tokens[p.pos+n]
}

func (p *parser) next() token {
	t := p.tokens[p.pos]
	if t.kind != tEOF {
		p.pos++
	}
	return t
}

func (p *parser) errorf(t token, format string, args ...any) error {
	where := "at the end of the query"
	if t.kind != tEOF {
		where = fmt.Sprintf("at position %d near %q", t.pos, t.text)
	}
	return fmt.Errorf("parse error %s: %s", where, fmt.Sprintf(format, args...))
}

func (p *parser) expect(op string) error {
	t := p.next()
	if !t.is(op) {
		return p.errorf(t, "expected %q", op)
	}
	return nil
}

func (p *parser) parseQuery() (*Query, error) {
	if p.peek().kind == tEOF {
		return nil, errors.New("the query is empty")
	}
	pipeline, err := p.parsePipeline()
	if err != nil {
		return nil, err
	}
	q := &Query{Pipeline: pipeline}
	if p.peek().is("|") && p.peekAt(1).kind == tIdent && metricsFunctions[p.peekAt(1).text] {
		p.next()
		if q.Metrics, err = p.parseMetrics(); err != nil {
			return nil, err
		}
		if p.peek().is("|") && p.peekAt(1).kind == tIdent && secondStageFunctions[p.peekAt(1).text] {
			if q.Metrics.Fn == "compare" {
				return nil, p.errorf(p.peekAt(1), "compare() keeps its own top values per attribute and takes no %s", p.peekAt(1).text)
			}
			p.next()
			if q.second, err = p.parseSecondStage(); err != nil {
				return nil, err
			}
		}
	}
	if p.peek().isIdent("with") {
		if err := p.skipHints(); err != nil {
			return nil, err
		}
	}
	if t := p.peek(); t.kind != tEOF {
		return nil, p.errorf(t, "unexpected %q", t.text)
	}
	return q, nil
}

// skipHints reads with(key=value, ...): hints for Tempo's planner, which have no
// meaning here.
func (p *parser) skipHints() error {
	p.next()
	if err := p.expect("("); err != nil {
		return err
	}
	for !p.peek().is(")") {
		if t := p.next(); t.kind != tIdent {
			return p.errorf(t, "expected a hint name")
		}
		if err := p.expect("="); err != nil {
			return err
		}
		if t := p.next(); t.kind == tEOF || t.kind == tOp {
			return p.errorf(t, "expected a hint value")
		}
		if !p.peek().is(",") {
			break
		}
		p.next()
	}
	return p.expect(")")
}

func (p *parser) atPipelineEnd() bool {
	t := p.peek()
	if t.kind == tEOF || t.is(")") || t.isIdent("with") {
		return true
	}
	if t.is("|") {
		n := p.peekAt(1)
		return n.kind == tIdent && (metricsFunctions[n.text] || secondStageFunctions[n.text])
	}
	return false
}

func (p *parser) parsePipeline() (*Pipeline, error) {
	pipeline := &Pipeline{}
	first, err := p.parseStage(true)
	if err != nil {
		return nil, err
	}
	pipeline.stages = append(pipeline.stages, first)
	for !p.atPipelineEnd() {
		t := p.peek()
		if !t.is("|") {
			return nil, p.errorf(t, "expected | between pipeline stages")
		}
		p.next()
		s, err := p.parseStage(false)
		if err != nil {
			return nil, err
		}
		pipeline.stages = append(pipeline.stages, s)
	}
	return pipeline, nil
}

func (p *parser) parseStage(first bool) (stage, error) {
	t := p.peek()
	if first && !p.startsSpanset() {
		return nil, p.errorf(t, "a query starts with a spanset filter such as { }")
	}
	switch {
	case t.isIdent("by"):
		p.next()
		if err := p.expect("("); err != nil {
			return nil, err
		}
		start := p.peek().pos
		e, err := p.parseField()
		if err != nil {
			return nil, err
		}
		end := p.peek().pos
		if err := p.expect(")"); err != nil {
			return nil, err
		}
		return &groupStage{e: e, text: "by(" + strings.TrimSpace(p.query[start:end]) + ")"}, nil
	case t.isIdent("select"):
		p.next()
		attrs, err := p.parseAttributeList()
		if err != nil {
			return nil, err
		}
		return &selectStage{attrs: attrs}, nil
	case t.isIdent("coalesce"):
		p.next()
		if err := p.expect("("); err != nil {
			return nil, err
		}
		return &coalesceStage{}, p.expect(")")
	}
	if p.startsSpanset() {
		e, err := p.parseSpansetOr()
		if err != nil {
			return nil, err
		}
		return &spansetStage{e: e}, nil
	}
	l, err := p.parseScalar()
	if err != nil {
		return nil, err
	}
	op := p.next()
	if op.kind != tOp || !comparisonOps[op.text] || op.text == "=~" || op.text == "!~" {
		return nil, p.errorf(op, "expected a comparison after the aggregate")
	}
	r, err := p.parseScalar()
	if err != nil {
		return nil, err
	}
	return &scalarFilter{op: op.text, l: l, r: r}, nil
}

// startsSpanset reports whether the next tokens begin a spanset expression: a
// filter, possibly behind opening parentheses.
func (p *parser) startsSpanset() bool {
	for i := 0; ; i++ {
		t := p.peekAt(i)
		if t.is("(") {
			continue
		}
		return t.is("{")
	}
}

func (p *parser) parseSpansetOr() (spansetExpr, error) {
	l, err := p.parseSpansetAnd()
	if err != nil {
		return nil, err
	}
	for p.peek().is("||") {
		p.next()
		r, err := p.parseSpansetAnd()
		if err != nil {
			return nil, err
		}
		l = &spansetOp{op: "||", l: l, r: r}
	}
	return l, nil
}

func (p *parser) parseSpansetAnd() (spansetExpr, error) {
	l, err := p.parseSpansetStructural()
	if err != nil {
		return nil, err
	}
	for p.peek().is("&&") {
		p.next()
		r, err := p.parseSpansetStructural()
		if err != nil {
			return nil, err
		}
		l = &spansetOp{op: "&&", l: l, r: r}
	}
	return l, nil
}

func (p *parser) parseSpansetStructural() (spansetExpr, error) {
	l, err := p.parseSpansetPrimary()
	if err != nil {
		return nil, err
	}
	for t := p.peek(); t.kind == tOp && structuralOps[t.text]; t = p.peek() {
		p.next()
		r, err := p.parseSpansetPrimary()
		if err != nil {
			return nil, err
		}
		l = &spansetOp{op: t.text, l: l, r: r}
	}
	return l, nil
}

func (p *parser) parseSpansetPrimary() (spansetExpr, error) {
	t := p.next()
	switch {
	case t.is("{"):
		if p.peek().is("}") {
			p.next()
			return &filterExpr{}, nil
		}
		cond, err := p.parseField()
		if err != nil {
			return nil, err
		}
		if err := p.expect("}"); err != nil {
			return nil, err
		}
		f := &filterExpr{cond: cond}
		walkAttributes(cond, func(a Attribute) {
			f.events = f.events || a.event()
			f.links = f.links || a.link()
		})
		return f, nil
	case t.is("("):
		pipeline, err := p.parsePipeline()
		if err != nil {
			return nil, err
		}
		if err := p.expect(")"); err != nil {
			return nil, err
		}
		if len(pipeline.stages) == 1 {
			if s, ok := pipeline.stages[0].(*spansetStage); ok {
				return s.e, nil
			}
		}
		return &pipelineExpr{p: pipeline}, nil
	}
	return nil, p.errorf(t, "expected a spanset filter { ... }")
}

// Field expressions, by increasing precedence: ||, &&, comparisons, + -, * / %,
// ^, then the unary ! and -.
func (p *parser) parseField() (expr, error) { return p.parseFieldOr() }

func (p *parser) parseFieldOr() (expr, error) {
	l, err := p.parseFieldAnd()
	if err != nil {
		return nil, err
	}
	for p.peek().is("||") {
		p.next()
		r, err := p.parseFieldAnd()
		if err != nil {
			return nil, err
		}
		l = &binaryExpr{op: "||", l: l, r: r}
	}
	return l, nil
}

func (p *parser) parseFieldAnd() (expr, error) {
	l, err := p.parseComparison()
	if err != nil {
		return nil, err
	}
	for p.peek().is("&&") {
		p.next()
		r, err := p.parseComparison()
		if err != nil {
			return nil, err
		}
		l = &binaryExpr{op: "&&", l: l, r: r}
	}
	return l, nil
}

func (p *parser) parseComparison() (expr, error) {
	l, err := p.parseAdditive()
	if err != nil {
		return nil, err
	}
	t := p.peek()
	if t.kind != tOp || !comparisonOps[t.text] {
		return l, nil
	}
	p.next()
	r, err := p.parseAdditive()
	if err != nil {
		return nil, err
	}
	b := &binaryExpr{op: t.text, l: l, r: r}
	if t.text == "=~" || t.text == "!~" {
		s, ok := r.(*staticExpr)
		if !ok || s.v.K != KindString {
			return nil, p.errorf(t, "%s takes a string regular expression on its right", t.text)
		}
		if b.re, err = labels.NewFastRegexMatcher(s.v.S); err != nil {
			return nil, p.errorf(t, "invalid regular expression %q: %v", s.v.S, err)
		}
	}
	return b, nil
}

func (p *parser) parseAdditive() (expr, error) {
	l, err := p.parseMultiplicative()
	if err != nil {
		return nil, err
	}
	for t := p.peek(); t.is("+") || t.is("-"); t = p.peek() {
		p.next()
		r, err := p.parseMultiplicative()
		if err != nil {
			return nil, err
		}
		l = &binaryExpr{op: t.text, l: l, r: r}
	}
	return l, nil
}

func (p *parser) parseMultiplicative() (expr, error) {
	l, err := p.parsePower()
	if err != nil {
		return nil, err
	}
	for t := p.peek(); t.is("*") || t.is("/") || t.is("%"); t = p.peek() {
		p.next()
		r, err := p.parsePower()
		if err != nil {
			return nil, err
		}
		l = &binaryExpr{op: t.text, l: l, r: r}
	}
	return l, nil
}

func (p *parser) parsePower() (expr, error) {
	l, err := p.parseUnary()
	if err != nil {
		return nil, err
	}
	if p.peek().is("^") {
		p.next()
		r, err := p.parsePower()
		if err != nil {
			return nil, err
		}
		return &binaryExpr{op: "^", l: l, r: r}, nil
	}
	return l, nil
}

func (p *parser) parseUnary() (expr, error) {
	t := p.peek()
	if t.is("!") || t.is("-") {
		p.next()
		if t.is("-") && p.peek().kind == tMinMagnitude {
			p.next()
			return &staticExpr{v: Int(math.MinInt64)}, nil
		}
		e, err := p.parseUnary()
		if err != nil {
			return nil, err
		}
		if s, ok := e.(*staticExpr); ok && t.text == "-" {
			switch s.v.K {
			case KindInt, KindDuration:
				if s.v.I == math.MinInt64 {
					return nil, p.errorf(t, "integer out of range")
				}
				s.v.I = -s.v.I
				return s, nil
			case KindFloat:
				s.v.F = -s.v.F
				return s, nil
			}
		}
		return &unaryExpr{op: t.text, e: e}, nil
	}
	return p.parseFieldPrimary()
}

func (p *parser) parseFieldPrimary() (expr, error) {
	t := p.next()
	switch t.kind {
	case tOp:
		if t.is("(") {
			e, err := p.parseField()
			if err != nil {
				return nil, err
			}
			return e, p.expect(")")
		}
	case tString:
		return &staticExpr{v: String(t.str)}, nil
	case tInt:
		return &staticExpr{v: Int(t.i)}, nil
	case tFloat:
		return &staticExpr{v: Float(t.f)}, nil
	case tDuration:
		return &staticExpr{v: Value{K: KindDuration, I: t.i}}, nil
	case tAttr:
		a, err := p.attribute(t)
		if err != nil {
			return nil, err
		}
		return &attrExpr{a: a}, nil
	case tIdent:
		if v, ok := staticKeywords[t.text]; ok {
			return &staticExpr{v: v}, nil
		}
		if in, ok := bareIntrinsics[t.text]; ok {
			return &attrExpr{a: Attribute{Name: t.text, Intrinsic: in, Text: t.text}}, nil
		}
		return nil, p.errorf(t, "unknown identifier; an attribute is written with its scope, such as span.%s or .%s", t.text, t.text)
	}
	return nil, p.errorf(t, "expected a value or an attribute")
}

func (p *parser) attribute(t token) (Attribute, error) {
	a := Attribute{Scope: t.scope, Name: t.str, Text: t.text}
	if t.intrinsic {
		in, ok := scopedIntrinsics[t.scope][t.str]
		if !ok {
			return Attribute{}, p.errorf(t, "unknown intrinsic %s", t.text)
		}
		a.Intrinsic = in
	}
	return a, nil
}

// parseScalar reads the operand of a scalar filter: an aggregate, a number or
// a duration, or arithmetic over them.
func (p *parser) parseScalar() (expr, error) {
	return p.scalarBinary(p.parseScalarProduct, "+", "-")
}

func (p *parser) parseScalarProduct() (expr, error) {
	return p.scalarBinary(p.parseScalarTerm, "*", "/")
}

func (p *parser) scalarBinary(term func() (expr, error), op1, op2 string) (expr, error) {
	l, err := term()
	if err != nil {
		return nil, err
	}
	for t := p.peek(); t.is(op1) || t.is(op2); t = p.peek() {
		p.next()
		r, err := term()
		if err != nil {
			return nil, err
		}
		l = &binaryExpr{op: t.text, l: l, r: r}
	}
	return l, nil
}

func (p *parser) parseScalarTerm() (expr, error) {
	t := p.next()
	switch {
	case t.kind == tIdent && spansetAggregates[t.text]:
		if err := p.expect("("); err != nil {
			return nil, err
		}
		agg := &aggregateExpr{fn: t.text}
		if t.text == "count" {
			return agg, p.expect(")")
		}
		e, err := p.parseField()
		if err != nil {
			return nil, err
		}
		agg.e = e
		return agg, p.expect(")")
	case t.kind == tInt:
		return &staticExpr{v: Int(t.i)}, nil
	case t.kind == tFloat:
		return &staticExpr{v: Float(t.f)}, nil
	case t.kind == tDuration:
		return &staticExpr{v: Value{K: KindDuration, I: t.i}}, nil
	case t.is("-"):
		if p.peek().kind == tMinMagnitude {
			p.next()
			return &staticExpr{v: Int(math.MinInt64)}, nil
		}
		e, err := p.parseScalarTerm()
		if err != nil {
			return nil, err
		}
		return &unaryExpr{op: "-", e: e}, nil
	case t.is("("):
		e, err := p.parseScalar()
		if err != nil {
			return nil, err
		}
		return e, p.expect(")")
	}
	return nil, p.errorf(t, "expected a spanset filter, an aggregate such as count() or avg(duration), by(), select() or coalesce()")
}

func (p *parser) parseAttributeList() ([]Attribute, error) {
	if err := p.expect("("); err != nil {
		return nil, err
	}
	var attrs []Attribute
	for {
		t := p.next()
		var a Attribute
		switch {
		case t.kind == tAttr:
			var err error
			if a, err = p.attribute(t); err != nil {
				return nil, err
			}
		case t.kind == tIdent && bareIntrinsics[t.text] != notIntrinsic:
			a = Attribute{Name: t.text, Intrinsic: bareIntrinsics[t.text], Text: t.text}
		default:
			return nil, p.errorf(t, "expected an attribute")
		}
		attrs = append(attrs, a)
		if !p.peek().is(",") {
			break
		}
		p.next()
	}
	return attrs, p.expect(")")
}

func (p *parser) parseMetrics() (*MetricsAggregate, error) {
	t := p.next()
	m := &MetricsAggregate{Fn: t.text}
	if err := p.expect("("); err != nil {
		return nil, err
	}
	switch t.text {
	case "rate", "count_over_time":
	case "compare":
		e, err := p.parseSpansetPrimary()
		if err != nil {
			return nil, err
		}
		f, ok := e.(*filterExpr)
		if !ok {
			return nil, p.errorf(p.peek(), "compare takes one spanset filter, such as compare({ status = error })")
		}
		m.Selection, m.TopN = f, defaultCompareTopN
		i := 0
		for ; p.peek().is(","); i++ {
			p.next()
			n := p.next()
			if n.kind != tInt || i > 2 {
				return nil, p.errorf(n, "compare takes a filter, then optionally the values to keep per attribute and a window's start and end in Unix nanoseconds")
			}
			switch i {
			case 0:
				if n.i < 1 || n.i > 1000 {
					return nil, p.errorf(n, "the number of values to keep is between 1 and 1000")
				}
				m.TopN = int(n.i)
			case 1:
				m.SelectionStart = n.i
			case 2:
				m.SelectionEnd = n.i
			}
		}
		if i == 2 || m.SelectionEnd < m.SelectionStart {
			return nil, p.errorf(p.peek(), "compare takes an ordered start and end, or neither")
		}
		if err := p.expect(")"); err != nil {
			return nil, err
		}
		m.HasWindow = i == 3
		if p.peek().isIdent("by") {
			return nil, p.errorf(p.peek(), "compare groups by every attribute itself and takes no by()")
		}
		return m, nil
	default:
		a, err := p.parseAttributeArg()
		if err != nil {
			return nil, err
		}
		if a.event() || a.link() {
			return nil, p.errorf(t, "metrics cannot aggregate event or link attributes")
		}
		m.Attr = &a
		if t.text == "quantile_over_time" {
			for p.peek().is(",") {
				p.next()
				q := p.next()
				var v float64
				switch q.kind {
				case tFloat:
					v = q.f
				case tInt:
					v = float64(q.i)
				default:
					return nil, p.errorf(q, "expected a quantile between 0 and 1")
				}
				if v < 0 || v > 1 {
					return nil, p.errorf(q, "a quantile is between 0 and 1")
				}
				if !slices.Contains(m.Quantiles, v) {
					m.Quantiles = append(m.Quantiles, v)
				}
			}
			if len(m.Quantiles) == 0 {
				return nil, p.errorf(p.peek(), "quantile_over_time takes at least one quantile, such as quantile_over_time(duration, .9)")
			}
		}
	}
	if err := p.expect(")"); err != nil {
		return nil, err
	}
	if p.peek().isIdent("by") {
		p.next()
		attrs, err := p.parseAttributeList()
		if err != nil {
			return nil, err
		}
		seen := map[string]bool{}
		for _, a := range attrs {
			if a.event() || a.link() {
				return nil, p.errorf(t, "metrics cannot group by event or link attributes")
			}
			if seen[a.Text] {
				return nil, p.errorf(t, "duplicate grouping attribute %s", a.Text)
			}
			seen[a.Text] = true
		}
		m.By = attrs
	}
	return m, nil
}

func (p *parser) parseAttributeArg() (Attribute, error) {
	t := p.next()
	switch {
	case t.kind == tAttr:
		return p.attribute(t)
	case t.kind == tIdent && bareIntrinsics[t.text] != notIntrinsic:
		return Attribute{Name: t.text, Intrinsic: bareIntrinsics[t.text], Text: t.text}, nil
	}
	return Attribute{}, p.errorf(t, "expected an attribute, such as duration or span.http.response.body.size")
}

func (p *parser) parseSecondStage() (*secondStage, error) {
	t := p.next()
	if err := p.expect("("); err != nil {
		return nil, err
	}
	n := p.next()
	if n.kind != tInt || n.i <= 0 {
		return nil, p.errorf(n, "%s takes a positive whole number", t.text)
	}
	return &secondStage{fn: t.text, n: int(n.i)}, p.expect(")")
}

// walkAttributes calls fn with every attribute an expression reads.
func walkAttributes(e expr, fn func(Attribute)) {
	switch e := e.(type) {
	case *binaryExpr:
		walkAttributes(e.l, fn)
		walkAttributes(e.r, fn)
	case *unaryExpr:
		walkAttributes(e.e, fn)
	case *attrExpr:
		fn(e.a)
	case *aggregateExpr:
		walkAttributes(e.e, fn)
	}
}
