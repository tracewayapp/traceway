package logquery

import (
	"fmt"
	"math"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"text/template"
	"time"

	"github.com/dustin/go-humanize"
	"github.com/prometheus/common/model"
	"github.com/prometheus/prometheus/model/labels"
)

// LogExpr is a stream selector and the pipeline its lines go through. Unwrap and
// PostUnwrap are only set inside a range aggregation.
type LogExpr struct {
	Matchers   []*labels.Matcher
	Stages     []Stage
	Unwrap     *Unwrap
	PostUnwrap []*LabelFilterStage
}

type Stage interface{ stage() }

type LineFilterStage struct {
	// Op is |=, !=, |~, !~, |> or !>.
	Op string
	// Values holds a filter and the alternatives chained to it with "or".
	Values  []string
	regexps []*regexp.Regexp
	pattern []*pattern
}

type ParserKind string

const (
	ParserJSON    ParserKind = "json"
	ParserLogfmt  ParserKind = "logfmt"
	ParserRegexp  ParserKind = "regexp"
	ParserPattern ParserKind = "pattern"
	ParserUnpack  ParserKind = "unpack"
)

type ExtractParam struct {
	Name string
	// Expr is the JSON path or logfmt key the label is read from.
	Expr string
	path []jsonPathPart
}

type ParserStage struct {
	Kind      ParserKind
	Params    []ExtractParam
	Strict    bool
	KeepEmpty bool
	regexp    *regexp.Regexp
	pattern   *pattern
}

type DecolorizeStage struct{}

type LabelFilterStage struct{ Expr LabelFilter }

type LineFormatStage struct {
	Template string
	tmpl     *template.Template
	fn       *templateFuncs
}

type LabelFormatOp struct {
	Dst string
	// Src renames a label; otherwise Template renders the new value.
	Src      string
	Template string
	tmpl     *template.Template
}

type LabelFormatStage struct {
	Ops []LabelFormatOp
	fn  *templateFuncs
}

type LabelItem struct {
	Name    string
	Matcher *labels.Matcher
}

type DropStage struct{ Items []LabelItem }

type KeepStage struct{ Items []LabelItem }

func (*LineFilterStage) stage()  {}
func (*ParserStage) stage()      {}
func (*DecolorizeStage) stage()  {}
func (*LabelFilterStage) stage() {}
func (*LineFormatStage) stage()  {}
func (*LabelFormatStage) stage() {}
func (*DropStage) stage()        {}
func (*KeepStage) stage()        {}

type Unwrap struct {
	Label string
	// Conv is "", "duration", "duration_seconds" or "bytes".
	Conv string
}

// LabelFilter is a label filter expression: comparisons joined by and/or.
type LabelFilter interface{ labelFilter() }

type BinaryLabelFilter struct {
	And         bool
	Left, Right LabelFilter
}

type StringLabelFilter struct{ Matcher *labels.Matcher }

type NumericKind int

const (
	NumericNumber NumericKind = iota
	NumericDuration
	NumericBytes
)

type NumericLabelFilter struct {
	Name  string
	Op    string
	Kind  NumericKind
	Value float64
}

func (*BinaryLabelFilter) labelFilter()  {}
func (*StringLabelFilter) labelFilter()  {}
func (*NumericLabelFilter) labelFilter() {}

type Grouping struct {
	Without bool
	Labels  []string
}

type RangeAgg struct {
	Func   string
	Param  float64
	Expr   *LogExpr
	Range  time.Duration
	Offset time.Duration
	// Grouping is the by or without clause of the range aggregation itself.
	Grouping *Grouping
}

// rangeFuncs lists the range aggregations and whether each needs (true), forbids
// (false) or accepts (absent from unwrapOptional) an unwrapped value.
var rangeFuncs = map[string]bool{
	"count_over_time":    false,
	"bytes_over_time":    false,
	"bytes_rate":         false,
	"absent_over_time":   false,
	"rate":               false,
	"rate_counter":       true,
	"sum_over_time":      true,
	"avg_over_time":      true,
	"min_over_time":      true,
	"max_over_time":      true,
	"stdvar_over_time":   true,
	"stddev_over_time":   true,
	"quantile_over_time": true,
	"first_over_time":    true,
	"last_over_time":     true,
}

var unwrapOptional = map[string]bool{"rate": true, "absent_over_time": true}

type parser struct {
	tokens []token
	i      int
	// inRange allows unwrap, which only a range aggregation reads.
	inRange bool
}

func (p *parser) peek() token { return p.tokens[p.i] }
func (p *parser) peekAt(n int) token {
	if p.i+n < len(p.tokens) {
		return p.tokens[p.i+n]
	}
	return p.tokens[len(p.tokens)-1]
}

func (p *parser) next() token {
	t := p.tokens[p.i]
	if t.kind != tokEOF {
		p.i++
	}
	return t
}

func (p *parser) expect(punct string) (token, error) {
	t := p.next()
	if !t.is(punct) {
		return t, errAt(t.pos, "expected %q, found %s", punct, t)
	}
	return t, nil
}

func (p *parser) expectString(what string) (token, error) {
	t := p.next()
	if t.kind != tokString {
		return t, errAt(t.pos, "expected a string for %s, found %s", what, t)
	}
	return t, nil
}

func (p *parser) expectIdent(what string) (token, error) {
	t := p.next()
	if t.kind != tokIdent {
		return t, errAt(t.pos, "expected %s, found %s", what, t)
	}
	return t, nil
}

// ParseLogExpr parses a log query: a stream selector and its pipeline.
func ParseLogExpr(query string) (*LogExpr, error) {
	if len(query) > MaxQueryLength {
		return nil, fmt.Errorf("the query is %d bytes long; a query may be at most %d", len(query), MaxQueryLength)
	}
	tokens, err := lex(query)
	if err != nil {
		return nil, err
	}
	return parseLogTokens(tokens)
}

func parseLogTokens(tokens []token) (*LogExpr, error) {
	p := &parser{tokens: tokens}
	expr, err := p.parseLogExprParens()
	if err != nil {
		return nil, err
	}
	if t := p.peek(); t.kind != tokEOF {
		return nil, errAt(t.pos, "unexpected %s after the log query", t)
	}
	return expr, nil
}

// ParseSelector parses a stream selector alone, as the match[] and query
// parameters of the label endpoints send it. An empty selector selects every
// stream.
func ParseSelector(query string) ([]*labels.Matcher, error) {
	if strings.TrimSpace(query) == "" {
		return nil, nil
	}
	expr, err := ParseLogExpr(query)
	if err != nil {
		return nil, err
	}
	if len(expr.Stages) > 0 {
		return nil, fmt.Errorf("expected a stream selector without a pipeline")
	}
	return expr.Matchers, nil
}

func (p *parser) parseLogExprParens() (*LogExpr, error) {
	if p.peek().is("(") {
		p.next()
		expr, err := p.parseLogExprParens()
		if err != nil {
			return nil, err
		}
		if _, err := p.expect(")"); err != nil {
			return nil, err
		}
		return expr, nil
	}
	return p.parseLogExpr()
}

func (p *parser) parseLogExpr() (*LogExpr, error) {
	matchers, err := p.parseSelector()
	if err != nil {
		return nil, err
	}
	expr := &LogExpr{Matchers: matchers}
	for {
		t := p.peek()
		switch {
		case t.is("|=") || t.is("!=") || t.is("|~") || t.is("!~") || t.is("|>") || t.is("!>"):
			p.next()
			stage, err := p.parseLineFilter(t)
			if err != nil {
				return nil, err
			}
			if expr.Unwrap != nil {
				return nil, errAt(t.pos, "only label filters may follow unwrap")
			}
			expr.Stages = append(expr.Stages, stage)
		case t.is("|"):
			p.next()
			if err := p.parsePipeStage(expr); err != nil {
				return nil, err
			}
		default:
			return expr, nil
		}
	}
}

func (p *parser) parseSelector() ([]*labels.Matcher, error) {
	open, err := p.expect("{")
	if err != nil {
		return nil, err
	}
	var matchers []*labels.Matcher
	for !p.peek().is("}") {
		m, err := p.parseMatcher()
		if err != nil {
			return nil, err
		}
		matchers = append(matchers, m)
		if p.peek().is(",") {
			p.next()
			continue
		}
		if !p.peek().is("}") {
			t := p.peek()
			return nil, errAt(t.pos, "expected \",\" or \"}\" in the stream selector, found %s", t)
		}
	}
	p.next()
	if len(matchers) == 0 {
		return nil, errAt(open.pos, "a stream selector needs at least one label matcher")
	}
	nonEmpty := false
	for _, m := range matchers {
		if !m.Matches("") {
			nonEmpty = true
			break
		}
	}
	if !nonEmpty {
		return nil, errAt(open.pos, "queries require at least one regexp or equality matcher that does not have an empty-compatible value. For instance, app=~\".*\" does not meet this requirement, but app=~\".+\" will")
	}
	return matchers, nil
}

func (p *parser) parseMatcher() (*labels.Matcher, error) {
	name := p.next()
	if name.kind != tokIdent && name.kind != tokString {
		return nil, errAt(name.pos, "expected a label name, found %s", name)
	}
	op := p.next()
	var mt labels.MatchType
	switch {
	case op.is("="):
		mt = labels.MatchEqual
	case op.is("!="):
		mt = labels.MatchNotEqual
	case op.is("=~"):
		mt = labels.MatchRegexp
	case op.is("!~"):
		mt = labels.MatchNotRegexp
	default:
		return nil, errAt(op.pos, "expected =, !=, =~ or !~ after %s, found %s", name.text, op)
	}
	value, err := p.expectString("the label value")
	if err != nil {
		return nil, err
	}
	m, err := labels.NewMatcher(mt, name.text, value.text)
	if err != nil {
		return nil, errAt(value.pos, "invalid regular expression %q: %v", value.text, err)
	}
	return m, nil
}

func (p *parser) parseLineFilter(op token) (*LineFilterStage, error) {
	stage := &LineFilterStage{Op: op.text}
	for {
		if t := p.peek(); t.isIdent("ip") {
			return nil, errAt(t.pos, "the ip() line filter is not supported")
		}
		value, err := p.expectString("the line filter")
		if err != nil {
			return nil, err
		}
		stage.Values = append(stage.Values, value.text)
		switch op.text {
		case "|~", "!~":
			re, err := regexp.Compile(value.text)
			if err != nil {
				return nil, errAt(value.pos, "invalid regular expression %q: %v", value.text, err)
			}
			stage.regexps = append(stage.regexps, re)
		case "|>", "!>":
			pat, err := parsePattern(value.text)
			if err != nil {
				return nil, errAt(value.pos, "invalid pattern %q: %v", value.text, err)
			}
			stage.pattern = append(stage.pattern, pat)
		}
		if !p.peek().isIdent("or") {
			return stage, nil
		}
		p.next()
	}
}

func (p *parser) parsePipeStage(expr *LogExpr) error {
	t := p.peek()
	if expr.Unwrap != nil {
		if t.kind == tokIdent && isStageKeyword(t.text) && !p.startsLabelFilter() {
			return errAt(t.pos, "only label filters may follow unwrap")
		}
		filter, err := p.parseLabelFilterOr()
		if err != nil {
			return err
		}
		expr.PostUnwrap = append(expr.PostUnwrap, &LabelFilterStage{Expr: filter})
		return nil
	}
	if t.kind == tokIdent && isStageKeyword(t.text) && !p.startsLabelFilter() {
		p.next()
		switch t.text {
		case "json", "logfmt":
			stage, err := p.parseExtractParser(ParserKind(t.text))
			if err != nil {
				return err
			}
			expr.Stages = append(expr.Stages, stage)
		case "unpack":
			expr.Stages = append(expr.Stages, &ParserStage{Kind: ParserUnpack})
		case "regexp":
			value, err := p.expectString("regexp")
			if err != nil {
				return err
			}
			re, err := regexp.Compile(value.text)
			if err != nil {
				return errAt(value.pos, "invalid regular expression %q: %v", value.text, err)
			}
			named := false
			for _, name := range re.SubexpNames() {
				if name != "" {
					if !validLabelName(name) {
						return errAt(value.pos, "invalid capture group name %q", name)
					}
					named = true
				}
			}
			if !named {
				return errAt(value.pos, "the regular expression %q has no named capture group", value.text)
			}
			expr.Stages = append(expr.Stages, &ParserStage{Kind: ParserRegexp, regexp: re})
		case "pattern":
			value, err := p.expectString("pattern")
			if err != nil {
				return err
			}
			pat, err := parsePattern(value.text)
			if err != nil {
				return errAt(value.pos, "invalid pattern %q: %v", value.text, err)
			}
			if len(pat.names()) == 0 {
				return errAt(value.pos, "the pattern %q captures nothing", value.text)
			}
			expr.Stages = append(expr.Stages, &ParserStage{Kind: ParserPattern, pattern: pat})
		case "decolorize":
			expr.Stages = append(expr.Stages, &DecolorizeStage{})
		case "line_format":
			value, err := p.expectString("line_format")
			if err != nil {
				return err
			}
			fn := newTemplateFuncs()
			tmpl, err := fn.parse(value.text)
			if err != nil {
				return errAt(value.pos, "invalid line_format template: %v", err)
			}
			expr.Stages = append(expr.Stages, &LineFormatStage{Template: value.text, tmpl: tmpl, fn: fn})
		case "label_format":
			stage, err := p.parseLabelFormat()
			if err != nil {
				return err
			}
			expr.Stages = append(expr.Stages, stage)
		case "drop", "keep":
			items, err := p.parseLabelItems(t.text)
			if err != nil {
				return err
			}
			if t.text == "drop" {
				expr.Stages = append(expr.Stages, &DropStage{Items: items})
			} else {
				expr.Stages = append(expr.Stages, &KeepStage{Items: items})
			}
		case "unwrap":
			if !p.inRange {
				return errAt(t.pos, "unwrap can only be used inside a range aggregation such as sum_over_time")
			}
			unwrap, err := p.parseUnwrap()
			if err != nil {
				return err
			}
			expr.Unwrap = unwrap
		}
		return nil
	}
	filter, err := p.parseLabelFilterOr()
	if err != nil {
		return err
	}
	expr.Stages = append(expr.Stages, &LabelFilterStage{Expr: filter})
	return nil
}

func isStageKeyword(name string) bool {
	switch name {
	case "json", "logfmt", "unpack", "regexp", "pattern", "decolorize", "line_format", "label_format", "drop", "keep", "unwrap":
		return true
	}
	return false
}

// startsLabelFilter reports whether the next tokens compare a label, so that a
// label named like a stage, as in | json="x", is still filtered.
func (p *parser) startsLabelFilter() bool {
	op := p.peekAt(1)
	if op.kind != tokPunct {
		return false
	}
	switch op.text {
	case "=", "!=", "=~", "!~", "==", ">", ">=", "<", "<=":
		return true
	}
	return false
}

func (p *parser) parseExtractParser(kind ParserKind) (*ParserStage, error) {
	stage := &ParserStage{Kind: kind}
	if kind == ParserLogfmt {
		for p.peek().is("-") && p.peekAt(1).is("-") && p.peekAt(2).kind == tokIdent {
			flag := p.peekAt(2)
			switch flag.text {
			case "strict":
				stage.Strict = true
			case "keep":
				// --keep-empty lexes as keep - empty.
				if !p.peekAt(3).is("-") || !p.peekAt(4).isIdent("empty") {
					return nil, errAt(flag.pos, "unknown logfmt flag")
				}
				stage.KeepEmpty = true
				p.i += 2
			default:
				return nil, errAt(flag.pos, "unknown logfmt flag --%s", flag.text)
			}
			p.i += 3
		}
	}
	for p.peek().kind == tokIdent && !p.startsLabelFilterAfterParams() {
		name := p.next()
		if !validLabelName(name.text) {
			return nil, errAt(name.pos, "invalid label name %q", name.text)
		}
		param := ExtractParam{Name: name.text, Expr: name.text}
		if p.peek().is("=") {
			p.next()
			value, err := p.expectString("the extraction expression")
			if err != nil {
				return nil, err
			}
			param.Expr = value.text
		}
		if kind == ParserJSON {
			path, err := parseJSONPath(param.Expr)
			if err != nil {
				return nil, errAt(name.pos, "invalid JSON expression %q: %v", param.Expr, err)
			}
			param.path = path
		}
		stage.Params = append(stage.Params, param)
		if !p.peek().is(",") {
			break
		}
		p.next()
	}
	return stage, nil
}

// startsLabelFilterAfterParams tells a parameter list from a label filter that
// follows a parser without a pipe, which LogQL does not allow, so an identifier
// followed by a comparison other than = is never a parameter.
func (p *parser) startsLabelFilterAfterParams() bool {
	op := p.peekAt(1)
	if op.kind != tokPunct {
		return false
	}
	switch op.text {
	case "!=", "=~", "!~", "==", ">", ">=", "<", "<=":
		return true
	case "=":
		return p.peekAt(2).kind != tokString
	}
	return false
}

func (p *parser) parseLabelFormat() (*LabelFormatStage, error) {
	stage := &LabelFormatStage{fn: newTemplateFuncs()}
	seen := map[string]bool{}
	for {
		dst, err := p.expectIdent("a label name")
		if err != nil {
			return nil, err
		}
		if !validLabelName(dst.text) || reservedLabel(dst.text) {
			return nil, errAt(dst.pos, "invalid label name %q", dst.text)
		}
		if seen[dst.text] {
			return nil, errAt(dst.pos, "label_format sets %s more than once", dst.text)
		}
		seen[dst.text] = true
		if _, err := p.expect("="); err != nil {
			return nil, err
		}
		src := p.next()
		op := LabelFormatOp{Dst: dst.text}
		switch src.kind {
		case tokIdent:
			op.Src = src.text
		case tokString:
			op.Template = src.text
			tmpl, err := stage.fn.parse(src.text)
			if err != nil {
				return nil, errAt(src.pos, "invalid label_format template: %v", err)
			}
			op.tmpl = tmpl
		default:
			return nil, errAt(src.pos, "expected a label name or a template, found %s", src)
		}
		stage.Ops = append(stage.Ops, op)
		if !p.peek().is(",") {
			return stage, nil
		}
		p.next()
	}
}

func (p *parser) parseLabelItems(stage string) ([]LabelItem, error) {
	var items []LabelItem
	for {
		if p.peekAt(1).kind == tokPunct && (p.peekAt(1).is("=") || p.peekAt(1).is("!=") || p.peekAt(1).is("=~") || p.peekAt(1).is("!~")) {
			m, err := p.parseMatcher()
			if err != nil {
				return nil, err
			}
			items = append(items, LabelItem{Name: m.Name, Matcher: m})
		} else {
			name, err := p.expectIdent("a label name for " + stage)
			if err != nil {
				return nil, err
			}
			items = append(items, LabelItem{Name: name.text})
		}
		if !p.peek().is(",") {
			return items, nil
		}
		p.next()
	}
}

func (p *parser) parseUnwrap() (*Unwrap, error) {
	t, err := p.expectIdent("the label to unwrap")
	if err != nil {
		return nil, err
	}
	switch t.text {
	case "duration", "duration_seconds", "bytes":
		if p.peek().is("(") {
			p.next()
			label, err := p.expectIdent("the label to unwrap")
			if err != nil {
				return nil, err
			}
			if _, err := p.expect(")"); err != nil {
				return nil, err
			}
			conv := t.text
			if conv == "duration_seconds" {
				conv = "duration"
			}
			return &Unwrap{Label: label.text, Conv: conv}, nil
		}
	}
	return &Unwrap{Label: t.text}, nil
}

func (p *parser) parseLabelFilterOr() (LabelFilter, error) {
	left, err := p.parseLabelFilterAnd()
	if err != nil {
		return nil, err
	}
	for p.peek().isIdent("or") {
		p.next()
		right, err := p.parseLabelFilterAnd()
		if err != nil {
			return nil, err
		}
		left = &BinaryLabelFilter{Left: left, Right: right}
	}
	return left, nil
}

func (p *parser) parseLabelFilterAnd() (LabelFilter, error) {
	left, err := p.parseLabelFilterPrimary()
	if err != nil {
		return nil, err
	}
	for {
		t := p.peek()
		switch {
		case t.isIdent("and"), t.is(","):
			p.next()
		case t.kind == tokIdent && t.text != "or" && p.startsLabelFilter():
			// Loki also reads predicates separated by a space as joined with and.
		default:
			return left, nil
		}
		right, err := p.parseLabelFilterPrimary()
		if err != nil {
			return nil, err
		}
		left = &BinaryLabelFilter{And: true, Left: left, Right: right}
	}
}

func (p *parser) parseLabelFilterPrimary() (LabelFilter, error) {
	if p.peek().is("(") {
		p.next()
		inner, err := p.parseLabelFilterOr()
		if err != nil {
			return nil, err
		}
		if _, err := p.expect(")"); err != nil {
			return nil, err
		}
		return inner, nil
	}
	name, err := p.expectIdent("a label filter")
	if err != nil {
		return nil, err
	}
	op := p.next()
	if op.kind != tokPunct {
		return nil, errAt(op.pos, "expected a comparison after %s, found %s", name.text, op)
	}
	switch op.text {
	case "=", "!=", "=~", "!~", "==", ">", ">=", "<", "<=":
	default:
		return nil, errAt(op.pos, "expected a comparison after %s, found %s", name.text, op)
	}
	if t := p.peek(); t.isIdent("ip") {
		return nil, errAt(t.pos, "the ip() label filter is not supported")
	}
	value := p.next()
	negative := false
	if value.is("-") {
		negative = true
		value = p.next()
		if value.kind != tokNumber {
			return nil, errAt(value.pos, "expected a number after -, found %s", value)
		}
	}
	switch value.kind {
	case tokString:
		var mt labels.MatchType
		switch op.text {
		case "=", "==":
			mt = labels.MatchEqual
		case "!=":
			mt = labels.MatchNotEqual
		case "=~":
			mt = labels.MatchRegexp
		case "!~":
			mt = labels.MatchNotRegexp
		default:
			return nil, errAt(op.pos, "%s compares numbers, durations or sizes, not the string %q", op.text, value.text)
		}
		m, err := labels.NewMatcher(mt, name.text, value.text)
		if err != nil {
			return nil, errAt(value.pos, "invalid regular expression %q: %v", value.text, err)
		}
		return &StringLabelFilter{Matcher: m}, nil
	case tokNumber:
		if op.text == "=~" || op.text == "!~" {
			return nil, errAt(op.pos, "%s needs a string", op.text)
		}
		cmp := op.text
		if cmp == "=" {
			cmp = "=="
		}
		filter, err := numericFilter(name.text, cmp, value)
		if err != nil {
			return nil, err
		}
		if negative {
			filter.Value = -filter.Value
		}
		return filter, nil
	}
	return nil, errAt(value.pos, "expected a value after %s %s, found %s", name.text, op.text, value)
}

func numericFilter(name, op string, value token) (*NumericLabelFilter, error) {
	if f, err := strconv.ParseFloat(value.text, 64); err == nil {
		return &NumericLabelFilter{Name: name, Op: op, Kind: NumericNumber, Value: f}, nil
	}
	if d, err := parseDuration(value.text); err == nil {
		return &NumericLabelFilter{Name: name, Op: op, Kind: NumericDuration, Value: d.Seconds()}, nil
	}
	if b, err := humanize.ParseBytes(value.text); err == nil {
		return &NumericLabelFilter{Name: name, Op: op, Kind: NumericBytes, Value: float64(b)}, nil
	}
	return nil, errAt(value.pos, "%q is not a number, a duration or a size", value.text)
}

// parseDuration reads a duration as Go writes one (1.5s, 300ms) or as Prometheus
// does (1d, 2w).
func parseDuration(s string) (time.Duration, error) {
	if d, err := time.ParseDuration(s); err == nil {
		return d, nil
	}
	d, err := model.ParseDuration(s)
	return time.Duration(d), err
}

func (p *parser) parseRangeAgg(name token) (*RangeAgg, error) {
	agg := &RangeAgg{Func: name.text}
	if _, err := p.expect("("); err != nil {
		return nil, err
	}
	if agg.Func == "quantile_over_time" {
		t := p.next()
		if t.kind != tokNumber {
			return nil, errAt(t.pos, "quantile_over_time takes the quantile first, found %s", t)
		}
		q, err := strconv.ParseFloat(t.text, 64)
		if err != nil {
			return nil, errAt(t.pos, "invalid quantile %q", t.text)
		}
		agg.Param = q
		if _, err := p.expect(","); err != nil {
			return nil, err
		}
	}
	p.inRange = true
	var expr *LogExpr
	var err error
	if p.peek().is("(") {
		p.next()
		if expr, err = p.parseLogExprParens(); err != nil {
			return nil, err
		}
		if _, err := p.expect(")"); err != nil {
			return nil, err
		}
	} else if expr, err = p.parseLogExpr(); err != nil {
		return nil, err
	}
	p.inRange = false
	agg.Expr = expr
	if _, err := p.expect("["); err != nil {
		return nil, err
	}
	rng := p.next()
	if rng.kind != tokNumber {
		return nil, errAt(rng.pos, "expected a range such as 5m, found %s", rng)
	}
	d, err := model.ParseDuration(rng.text)
	if err != nil || d <= 0 {
		return nil, errAt(rng.pos, "invalid range %q", rng.text)
	}
	agg.Range = time.Duration(d)
	if _, err := p.expect("]"); err != nil {
		return nil, err
	}
	if p.peek().isIdent("offset") {
		p.next()
		neg := false
		if p.peek().is("-") {
			p.next()
			neg = true
		}
		off := p.next()
		d, err := model.ParseDuration(off.text)
		if off.kind != tokNumber || err != nil {
			return nil, errAt(off.pos, "invalid offset %s", off)
		}
		agg.Offset = time.Duration(d)
		if neg {
			agg.Offset = -agg.Offset
		}
	}
	if _, err := p.expect(")"); err != nil {
		return nil, err
	}
	if t := p.peek(); t.isIdent("by") || t.isIdent("without") {
		grouping, err := p.parseGrouping()
		if err != nil {
			return nil, err
		}
		agg.Grouping = grouping
	}
	return agg, agg.validate(name.pos)
}

func (p *parser) parseGrouping() (*Grouping, error) {
	g := &Grouping{Without: p.next().text == "without"}
	if _, err := p.expect("("); err != nil {
		return nil, err
	}
	for !p.peek().is(")") {
		t := p.next()
		if t.kind != tokIdent && t.kind != tokString {
			return nil, errAt(t.pos, "expected a label name, found %s", t)
		}
		if slices.Contains(g.Labels, t.text) {
			return nil, errAt(t.pos, "duplicate grouping label %q", t.text)
		}
		g.Labels = append(g.Labels, t.text)
		if !p.peek().is(")") {
			if _, err := p.expect(","); err != nil {
				return nil, err
			}
		}
	}
	p.next()
	return g, nil
}

func (a *RangeAgg) validate(pos int) error {
	if a.Func == "rate_counter" {
		return errAt(pos, "rate_counter is not supported; use rate or sum_over_time")
	}
	needs := rangeFuncs[a.Func]
	switch {
	case a.Expr.Unwrap == nil && needs:
		return errAt(pos, "%s needs an unwrapped value, as in %s({...} | unwrap latency [5m])", a.Func, a.Func)
	case a.Expr.Unwrap != nil && !needs && !unwrapOptional[a.Func]:
		return errAt(pos, "%s counts lines and cannot take an unwrapped value", a.Func)
	case a.Func == "quantile_over_time" && (a.Param < 0 || a.Param > 1 || math.IsNaN(a.Param)):
		return errAt(pos, "the quantile must be between 0 and 1")
	}
	if a.Range > MaxRange-a.Offset.Abs() {
		return errAt(pos, "the range and offset of %s exceed the limit; a query may read at most %s", a.Func, MaxRange)
	}
	if a.Grouping != nil && a.Expr.Unwrap == nil && a.Func != "absent_over_time" {
		return errAt(pos, "grouping is only allowed on range aggregations of unwrapped values; group with sum by (...) instead")
	}
	return nil
}

var labelNameRe = regexp.MustCompile(`^[a-zA-Z_][a-zA-Z0-9_]*$`)

func validLabelName(name string) bool { return labelNameRe.MatchString(name) }
