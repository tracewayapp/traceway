package logquery

import (
	"strconv"
	"strings"
	"time"

	"github.com/dustin/go-humanize"
)

// process runs a line through the pipeline. It returns the line as the pipeline
// left it, or false when a filter dropped it.
func (e *LogExpr) process(ts time.Time, line string, l *lineLabels) (string, bool) {
	for _, stage := range e.Stages {
		var keep bool
		if line, keep = applyStage(stage, ts, line, l); !keep {
			return line, false
		}
	}
	return line, true
}

func applyStage(stage Stage, ts time.Time, line string, l *lineLabels) (string, bool) {
	switch s := stage.(type) {
	case *LineFilterStage:
		return line, s.matches(line)
	case *ParserStage:
		return s.apply(line, l), true
	case *DecolorizeStage:
		return decolorize(line), true
	case *LabelFilterStage:
		return line, evalLabelFilter(s.Expr, l)
	case *LineFormatStage:
		out, err := s.fn.render(s.tmpl, line, ts, l.values())
		if err != nil {
			l.setErr(errTemplate, err.Error())
			return line, true
		}
		return out, true
	case *LabelFormatStage:
		s.apply(ts, line, l)
	case *DropStage:
		for _, item := range s.Items {
			if item.Matcher == nil || item.Matcher.Matches(l.get(item.Name)) {
				l.del(item.Name)
			}
		}
	case *KeepStage:
		s.apply(l)
	}
	return line, true
}

func (s *LineFilterStage) matches(line string) bool {
	any := false
	for i, v := range s.Values {
		switch s.Op {
		case "|=", "!=":
			any = strings.Contains(line, v)
		case "|~", "!~":
			any = s.regexps[i].MatchString(line)
		case "|>", "!>":
			any = s.pattern[i].matches(line)
		}
		if any {
			break
		}
	}
	if s.Op[0] == '!' {
		return !any
	}
	return any
}

func (s *LabelFormatStage) apply(ts time.Time, line string, l *lineLabels) {
	// Every template of one stage reads the labels as they were before it.
	var data map[string]string
	for _, op := range s.Ops {
		if op.tmpl != nil && data == nil {
			data = l.values()
		}
	}
	renames := map[string]bool{}
	for _, op := range s.Ops {
		if op.tmpl == nil {
			if v, ok := l.m[op.Src]; ok {
				l.m[op.Dst] = entry{v.value, catParsed}
				if op.Src != op.Dst {
					renames[op.Src] = true
				}
			}
			continue
		}
		out, err := s.fn.render(op.tmpl, line, ts, data)
		if err != nil {
			l.setErr(errTemplate, err.Error())
			continue
		}
		l.set(op.Dst, out, catParsed)
	}
	for _, op := range s.Ops {
		delete(renames, op.Dst)
	}
	for name := range renames {
		l.del(name)
	}
}

func (s *KeepStage) apply(l *lineLabels) {
	for name, e := range l.m {
		kept := false
		for _, item := range s.Items {
			if item.Name == name && (item.Matcher == nil || item.Matcher.Matches(e.value)) {
				kept = true
				break
			}
		}
		if !kept {
			delete(l.m, name)
		}
	}
}

func evalLabelFilter(f LabelFilter, l *lineLabels) bool {
	switch filter := f.(type) {
	case *BinaryLabelFilter:
		left := evalLabelFilter(filter.Left, l)
		if filter.And {
			return left && evalLabelFilter(filter.Right, l)
		}
		return left || evalLabelFilter(filter.Right, l)
	case *StringLabelFilter:
		return filter.Matcher.Matches(l.get(filter.Matcher.Name))
	case *NumericLabelFilter:
		// Once a line has an error, only string filters can drop it, as in Loki.
		if l.hasErr() {
			return true
		}
		raw, ok := l.m[filter.Name]
		if !ok {
			return false
		}
		value, err := convertValue(raw.value, filter.Kind)
		if err != nil {
			l.setErr(errLabelFilter, err.Error())
			return true
		}
		return compare(value, filter.Op, filter.Value)
	}
	return false
}

func convertValue(raw string, kind NumericKind) (float64, error) {
	raw = strings.TrimSpace(raw)
	switch kind {
	case NumericDuration:
		d, err := parseDuration(raw)
		return d.Seconds(), err
	case NumericBytes:
		b, err := humanize.ParseBytes(raw)
		return float64(b), err
	}
	return strconv.ParseFloat(raw, 64)
}

func compare(a float64, op string, b float64) bool {
	switch op {
	case "==":
		return a == b
	case "!=":
		return a != b
	case ">":
		return a > b
	case ">=":
		return a >= b
	case "<":
		return a < b
	case "<=":
		return a <= b
	}
	return false
}

// unwrap reads the value a range aggregation of unwrapped values aggregates and
// takes its label off the line.
func (u *Unwrap) unwrap(l *lineLabels) (float64, bool) {
	raw, ok := l.m[u.Label]
	l.del(u.Label)
	if !ok {
		l.setErr(errSample, "the label "+u.Label+" is missing")
		return 0, false
	}
	var value float64
	var err error
	switch u.Conv {
	case "duration":
		value, err = convertValue(raw.value, NumericDuration)
	case "bytes":
		value, err = convertValue(raw.value, NumericBytes)
	default:
		value, err = convertValue(raw.value, NumericNumber)
	}
	if err != nil {
		l.setErr(errSample, err.Error())
		return 0, false
	}
	return value, true
}
