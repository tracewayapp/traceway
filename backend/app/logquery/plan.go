package logquery

import (
	"slices"
	"strings"
	"time"

	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// plan is the part of a log expression SQL can apply. filter may keep lines the
// expression drops; exact says it keeps exactly the lines the expression keeps,
// with their text and labels unchanged, so SQL can also count and limit them.
type plan struct {
	conditions   []shared.LogQLCondition
	lineContains []string
	lineExcludes []string
	exact        bool
	bodySearch   bool
}

func (p plan) filter() shared.LogQLFilter {
	return shared.LogQLFilter{Conditions: p.conditions, LineContains: p.lineContains, LineExcludes: p.lineExcludes}
}

// sqlField names the column or attribute a label is read from in SQL, when there
// is exactly one. service_name and detected_level are columns; a label without an
// underscore can only be the attribute of that very name, since escaping turns
// every other character into one.
func sqlField(name string) (shared.LogQLField, bool) {
	switch name {
	case LabelServiceName:
		return shared.LogQLField{Kind: shared.LogQLService}, true
	case LabelDetectedLevel:
		return shared.LogQLField{Kind: shared.LogQLLevel}, true
	}
	if name == "" || strings.Contains(name, "_") {
		return shared.LogQLField{}, false
	}
	for i := 0; i < len(name); i++ {
		if !isAlnum(name[i]) {
			return shared.LogQLField{}, false
		}
	}
	if name[0] >= '0' && name[0] <= '9' {
		return shared.LogQLField{}, false
	}
	return shared.LogQLField{Kind: shared.LogQLAttribute, Key: name}, true
}

// matcherCondition turns a label matcher into a condition SQL applies exactly.
func matcherCondition(m *labels.Matcher) (shared.LogQLCondition, bool) {
	field, ok := sqlField(m.Name)
	if !ok {
		return shared.LogQLCondition{}, false
	}
	if field.Kind == shared.LogQLLevel {
		// A line always has one of a few levels, so any matcher is a list of them.
		var values []string
		for _, name := range shared.LogQLLevelNames {
			if m.Matches(name) {
				values = append(values, name)
			}
		}
		return shared.LogQLCondition{Field: field, Values: values}, true
	}
	switch m.Type {
	case labels.MatchEqual:
		return shared.LogQLCondition{Field: field, Values: []string{m.Value}}, true
	case labels.MatchNotEqual:
		return shared.LogQLCondition{Field: field, Values: []string{m.Value}, Negate: true}, true
	}
	values := m.SetMatches()
	if len(values) == 0 {
		return shared.LogQLCondition{}, false
	}
	return shared.LogQLCondition{Field: field, Values: values, Negate: m.Type == labels.MatchNotRegexp}, true
}

// planFor works out what SQL can apply of a log expression: its matchers, and the
// filters of its pipeline up to the first stage that changes what they would see.
func planFor(e *LogExpr) plan {
	p := plan{exact: e.Unwrap == nil, bodySearch: e.searchesBody()}
	for _, m := range e.Matchers {
		if c, ok := matcherCondition(m); ok {
			p.conditions = append(p.conditions, c)
		} else {
			p.exact = false
		}
	}
	lineChanged, labelsChanged, mayErr := false, false, false
	for _, stage := range e.Stages {
		switch s := stage.(type) {
		case *LineFilterStage:
			switch {
			case lineChanged:
				p.exact = false
			case s.Op == "|=" && len(s.Values) == 1:
				p.lineContains = append(p.lineContains, s.Values[0])
			case s.Op == "!=":
				p.lineExcludes = append(p.lineExcludes, s.Values...)
			default:
				p.exact = false
			}
		case *LabelFilterStage:
			conds, ok := filterConditions(s.Expr, mayErr)
			if ok && !labelsChanged {
				p.conditions = append(p.conditions, conds...)
			} else {
				p.exact = false
			}
			// A number, duration or size that does not convert sets __error__.
			mayErr = mayErr || comparesNumbers(s.Expr)
		case *DropStage:
			if !dropsOnlyErrors(s) {
				labelsChanged = true
				p.exact = false
			}
		case *DecolorizeStage, *LineFormatStage:
			lineChanged = true
			p.exact = false
			mayErr = true
		default:
			if ps, ok := s.(*ParserStage); ok && ps.Kind == ParserUnpack {
				lineChanged = true
			}
			labelsChanged, mayErr = true, true
			p.exact = false
		}
	}
	return p
}

// Parsing for display alone is fine. Once a parser or template can put
// body data into labels (including __error__), a later label filter can
// search that data just like a line filter.
func (e *LogExpr) searchesBody() bool {
	var bodyLabels bool
	for _, stage := range e.Stages {
		switch s := stage.(type) {
		case *LineFilterStage:
			return true
		case *ParserStage:
			bodyLabels = true
		case *LineFormatStage:
			bodyLabels = bodyLabels || strings.Contains(s.Template, "__line__")
		case *LabelFormatStage:
			for _, op := range s.Ops {
				bodyLabels = bodyLabels || strings.Contains(op.Template, "__line__")
			}
		case *LabelFilterStage:
			if bodyLabels {
				return true
			}
		}
	}
	return bodyLabels && len(e.PostUnwrap) > 0
}

// A selector such as service_name=~".+" still scans every body. For
// longer searches require a positive constraint the store can apply.
func (p plan) checkBodySearch(span time.Duration) error {
	if !p.bodySearch || span <= shared.UnscopedBodySearchRange {
		return nil
	}
	for _, c := range p.conditions {
		if c.Negate || slices.Contains(c.Values, "") {
			continue
		}
		if c.Field.Kind != shared.LogQLLevel || len(c.Values) < len(shared.LogQLLevelNames) {
			return nil
		}
	}
	return execution("body search over more than 24 hours requires a specific service, level or attribute filter; narrow the range or add a filter such as service_name=\"api\"")
}

// filterConditions turns a label filter of string comparisons joined with and
// into conditions. A filter on __error__ before anything could set one compares
// against nothing, and holds for every line or none.
func filterConditions(f LabelFilter, mayErr bool) ([]shared.LogQLCondition, bool) {
	switch filter := f.(type) {
	case *BinaryLabelFilter:
		if !filter.And {
			return nil, false
		}
		left, ok := filterConditions(filter.Left, mayErr)
		if !ok {
			return nil, false
		}
		right, ok := filterConditions(filter.Right, mayErr)
		return append(left, right...), ok
	case *StringLabelFilter:
		m := filter.Matcher
		if (m.Name == LabelError || m.Name == LabelErrorDetails) && !mayErr {
			if m.Matches("") {
				return nil, true
			}
			// A level condition without values keeps no line.
			return []shared.LogQLCondition{{Field: shared.LogQLField{Kind: shared.LogQLLevel}}}, true
		}
		c, ok := matcherCondition(m)
		if !ok {
			return nil, false
		}
		return []shared.LogQLCondition{c}, true
	}
	return nil, false
}

func comparesNumbers(f LabelFilter) bool {
	switch filter := f.(type) {
	case *BinaryLabelFilter:
		return comparesNumbers(filter.Left) || comparesNumbers(filter.Right)
	case *NumericLabelFilter:
		return true
	}
	return false
}

func dropsOnlyErrors(s *DropStage) bool {
	for _, item := range s.Items {
		if item.Name != LabelError && item.Name != LabelErrorDetails {
			return false
		}
	}
	return true
}
