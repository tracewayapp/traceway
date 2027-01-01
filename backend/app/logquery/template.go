package logquery

import (
	"encoding/base64"
	"errors"
	"fmt"
	"math"
	"math/big"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"text/template"
	"text/template/parse"
	"time"
	"unicode"
	"unicode/utf8"
)

// templateFuncs holds the line a template is rendered for, which __line__ and
// __timestamp__ return. A query evaluates its lines one at a time.
type templateFuncs struct {
	line string
	ts   time.Time
}

func newTemplateFuncs() *templateFuncs { return &templateFuncs{} }

func (f *templateFuncs) parse(text string) (*template.Template, error) {
	t, err := template.New("").Option("missingkey=zero").Funcs(f.funcMap()).Parse(text)
	if err != nil {
		return nil, err
	}
	// A loop or recursive call can do unbounded work without ever writing.
	if !boundedActions(t.Tree.Root) {
		return nil, errors.New("range and template calls are not supported")
	}
	return t, nil
}

func boundedActions(list *parse.ListNode) bool {
	if list == nil {
		return true
	}
	for _, node := range list.Nodes {
		switch n := node.(type) {
		case *parse.RangeNode, *parse.TemplateNode:
			return false
		case *parse.IfNode:
			if !boundedActions(n.List) || !boundedActions(n.ElseList) {
				return false
			}
		case *parse.WithNode:
			if !boundedActions(n.List) || !boundedActions(n.ElseList) {
				return false
			}
		}
	}
	return true
}

const maxPrintfWidth = 1000

var printfVerb = regexp.MustCompile(`(?s)%[-+# 0]*(\d*)(\.\d*)?(.)`)

// maxTemplateOutput bounds what one line_format or label_format renders:
// formatters may expand even a short line many times.
const maxTemplateOutput = 64 << 10

var errTooManyMatches = errors.New("too many regular expression matches")
var errTemplateTooLong = fmt.Errorf("the template renders more than %d bytes", maxTemplateOutput)

type cappedWriter struct{ strings.Builder }

func (w *cappedWriter) Write(p []byte) (int, error) {
	if w.Len()+len(p) > maxTemplateOutput {
		return 0, errTemplateTooLong
	}
	return w.Builder.Write(p)
}

func (f *templateFuncs) render(tmpl *template.Template, line string, ts time.Time, data map[string]string) (string, error) {
	f.line, f.ts = line, ts
	var b cappedWriter
	if err := tmpl.Execute(&b, data); err != nil {
		return "", err
	}
	return b.String(), nil
}

// A variadic helper can receive the same string or map many times. Bound
// the input before fmt copies it, including padding on each map element.
func formatSize(arg any, width int) int {
	switch v := arg.(type) {
	case string:
		return max(len(v), width)
	case map[string]string:
		n := 0
		for k, value := range v {
			n += max(width, len(k)) + max(width, len(value)) + 2
		}
		return n
	}
	return width
}

func boundedFormat(format func(...any) string) func(...any) (string, error) {
	return func(args ...any) (string, error) {
		left := maxTemplateOutput
		for _, arg := range args {
			left -= formatSize(arg, 0)
			if left < 0 {
				return "", errTemplateTooLong
			}
		}
		return boundedString(format(args...))
	}
}

func boundedPrintf(format string, args ...any) (string, error) {
	if len(format) > maxTemplateOutput {
		return "", errTemplateTooLong
	}
	left, i := maxTemplateOutput, 0
	for _, m := range printfVerb.FindAllStringSubmatch(format, -1) {
		switch m[3] {
		case "%":
			continue
		case "*", "[":
			return "", errors.New("printf requires fixed widths and sequential arguments")
		}
		width, _ := strconv.Atoi(m[1])
		precision, _ := strconv.Atoi(strings.TrimPrefix(m[2], "."))
		if max(width, precision) > maxPrintfWidth {
			return "", fmt.Errorf("printf width or precision is over %d", maxPrintfWidth)
		}
		if i >= len(args) {
			continue
		}
		arg := args[i]
		if s, ok := arg.(string); ok && m[2] != "" {
			arg = printfPrefix(s, m[3], precision)
		}
		left -= formatSize(arg, width)
		if left < 0 {
			return "", errTemplateTooLong
		}
		i++
	}
	for _, extra := range args[i:] {
		left -= formatSize(extra, 0)
		if left < 0 {
			return "", errTemplateTooLong
		}
	}
	return boundedString(fmt.Sprintf(format, args...))
}

// String precision counts runes except for hexadecimal output.
func printfPrefix(s, verb string, precision int) string {
	switch verb {
	case "x", "X":
		return s[:min(precision, len(s))]
	case "s", "q", "v":
		return s[:runeOffset(s, precision)]
	}
	return s
}

// funcMap is the subset of Loki's template functions that need no state beyond
// the line: strings, numbers, dates and encodings.
func (f *templateFuncs) funcMap() template.FuncMap {
	return template.FuncMap{
		"__line__":      func() string { return f.line },
		"__timestamp__": func() time.Time { return f.ts },

		"ToLower":    strings.ToLower,
		"ToUpper":    strings.ToUpper,
		"Replace":    boundedReplace,
		"Trim":       strings.Trim,
		"TrimLeft":   strings.TrimLeft,
		"TrimRight":  strings.TrimRight,
		"TrimPrefix": strings.TrimPrefix,
		"TrimSuffix": strings.TrimSuffix,
		"TrimSpace":  strings.TrimSpace,
		"lower":      strings.ToLower,
		"upper":      strings.ToUpper,
		"title":      titleCase,
		"trim":       strings.TrimSpace,
		"trimAll":    func(cut, s string) string { return strings.Trim(s, cut) },
		"trimPrefix": func(prefix, s string) string { return strings.TrimPrefix(s, prefix) },
		"trimSuffix": func(suffix, s string) string { return strings.TrimSuffix(s, suffix) },
		"replace":    func(old, new, s string) (string, error) { return boundedReplace(s, old, new, -1) },
		"contains":   func(substr, s string) bool { return strings.Contains(s, substr) },
		"hasPrefix":  func(prefix, s string) bool { return strings.HasPrefix(s, prefix) },
		"hasSuffix":  func(suffix, s string) bool { return strings.HasSuffix(s, suffix) },
		"repeat": func(n int, s string) (string, error) {
			n = max(0, min(n, 1000))
			if n > 0 && len(s) > maxTemplateOutput/n {
				return "", errTemplateTooLong
			}
			return strings.Repeat(s, n), nil
		},
		"trunc":      truncate,
		"substr":     substr,
		"indent":     indent,
		"nindent":    func(n int, s string) (string, error) { v, err := indent(n, s); return "\n" + v, err },
		"alignLeft":  func(n int, s string) string { return align(n, s, false) },
		"alignRight": func(n int, s string) string { return align(n, s, true) },
		"default": func(d any, given ...any) any {
			if len(given) == 0 || given[0] == nil || given[0] == "" {
				return d
			}
			return given[0]
		},
		"count": func(expr, s string) (int, error) {
			re, err := regexp.Compile(expr)
			if err != nil {
				return 0, err
			}
			matches := re.FindAllStringIndex(s, maxTemplateOutput+1)
			if len(matches) > maxTemplateOutput {
				return 0, errTooManyMatches
			}
			return len(matches), nil
		},
		"regexReplaceAll":        boundedRegex(false),
		"regexReplaceAllLiteral": boundedRegex(true),
		"print":                  boundedFormat(fmt.Sprint),
		"println":                boundedFormat(fmt.Sprintln),
		"printf":                 boundedPrintf,
		"html":                   boundedFormat(template.HTMLEscaper),
		"js":                     boundedFormat(template.JSEscaper),
		"urlquery":               boundedFormat(template.URLQueryEscaper),
		"urlencode": func(s string) (string, error) {
			if len(s) > maxTemplateOutput {
				return "", errTemplateTooLong
			}
			return boundedString(url.QueryEscape(s))
		},
		"urldecode": url.QueryUnescape,
		"b64enc": func(s string) (string, error) {
			if base64.StdEncoding.EncodedLen(len(s)) > maxTemplateOutput {
				return "", errTemplateTooLong
			}
			return base64.StdEncoding.EncodeToString([]byte(s)), nil
		},
		"b64dec": func(s string) string {
			out, err := base64.StdEncoding.DecodeString(s)
			if err != nil {
				return err.Error()
			}
			return string(out)
		},

		"int":     toInt,
		"float64": toFloat,
		"add":     checkedInteger((*big.Int).Add),
		"sub":     func(a, b any) (int64, error) { return checkedInteger((*big.Int).Sub)(a, b) },
		"mul":     checkedInteger((*big.Int).Mul),
		"div": func(a, b any) int64 {
			if toInt(b) == 0 {
				return 0
			}
			return toInt(a) / toInt(b)
		},
		"mod": func(a, b any) int64 {
			if toInt(b) == 0 {
				return 0
			}
			return toInt(a) % toInt(b)
		},
		"addf":  fold(toFloat, func(a, b float64) float64 { return a + b }),
		"subf":  fold(toFloat, func(a, b float64) float64 { return a - b }),
		"mulf":  fold(toFloat, func(a, b float64) float64 { return a * b }),
		"divf":  fold(toFloat, func(a, b float64) float64 { return a / b }),
		"max":   fold(toInt, func(a, b int64) int64 { return max(a, b) }),
		"min":   fold(toInt, func(a, b int64) int64 { return min(a, b) }),
		"maxf":  fold(toFloat, math.Max),
		"minf":  fold(toFloat, math.Min),
		"ceil":  func(a any) float64 { return math.Ceil(toFloat(a)) },
		"floor": func(a any) float64 { return math.Floor(toFloat(a)) },
		"round": round,

		"now":             time.Now,
		"unixEpoch":       func(t time.Time) string { return strconv.FormatInt(t.Unix(), 10) },
		"unixEpochMillis": func(t time.Time) string { return strconv.FormatInt(t.UnixMilli(), 10) },
		"unixEpochNanos":  func(t time.Time) string { return strconv.FormatInt(t.UnixNano(), 10) },
		"date":            func(layout string, t time.Time) string { return t.Format(layout) },
		"toDate": func(layout, s string) time.Time {
			t, _ := time.ParseInLocation(layout, s, time.Local)
			return t
		},
		"toDateInZone": func(layout, zone, s string) time.Time {
			loc, err := time.LoadLocation(zone)
			if err != nil {
				loc = time.UTC
			}
			t, _ := time.ParseInLocation(layout, s, loc)
			return t
		},
		"unixToTime": func(s string) (time.Time, error) {
			n, err := strconv.ParseInt(s, 10, 64)
			if err != nil {
				return time.Time{}, fmt.Errorf("unixToTime: %q is not a number", s)
			}
			switch len(s) {
			case 10:
				return time.Unix(n, 0).UTC(), nil
			case 13:
				return time.UnixMilli(n).UTC(), nil
			case 16:
				return time.UnixMicro(n).UTC(), nil
			case 19:
				return time.Unix(0, n).UTC(), nil
			}
			return time.Time{}, fmt.Errorf("unixToTime: %q is not a timestamp in seconds, milliseconds, microseconds or nanoseconds", s)
		},
	}
}

func checkedInteger(op func(*big.Int, *big.Int, *big.Int) *big.Int) func(any, ...any) (int64, error) {
	return func(first any, rest ...any) (int64, error) {
		v := big.NewInt(toInt(first))
		for _, arg := range rest {
			op(v, v, big.NewInt(toInt(arg)))
			if !v.IsInt64() {
				return 0, errors.New("integer overflow")
			}
		}
		return v.Int64(), nil
	}
}

func fold[T any](convert func(any) T, op func(T, T) T) func(any, ...any) T {
	return func(first any, rest ...any) T {
		v := convert(first)
		for _, arg := range rest {
			v = op(v, convert(arg))
		}
		return v
	}
}

// round takes two optional arguments, as in Loki: the decimal places to keep
// and the fraction of the last place that rounds up (0.5 when absent).
func round(a any, opts ...any) float64 {
	v, places, roundOn := toFloat(a), int64(0), 0.5
	if len(opts) > 0 {
		places = max(-308, min(toInt(opts[0]), 308))
	}
	if len(opts) > 1 {
		roundOn = toFloat(opts[1])
	}
	pow := math.Pow10(int(places))
	scaled := math.Abs(v) * pow
	// From 2^53 a float64 has no fraction left to round.
	if scaled >= 1<<53 {
		return v
	}
	whole, frac := math.Modf(scaled)
	if frac > 0 && frac >= roundOn {
		whole++
	}
	return math.Copysign(whole/pow, v)
}

func boundedString(s string) (string, error) {
	if len(s) > maxTemplateOutput {
		return "", errTemplateTooLong
	}
	return s, nil
}

func boundedReplace(s, old, repl string, n int) (string, error) {
	count := strings.Count(s, old)
	if n >= 0 {
		count = min(n, count)
	}
	if len(s)+count*(len(repl)-len(old)) > maxTemplateOutput {
		return "", errTemplateTooLong
	}
	return strings.Replace(s, old, repl, n), nil
}

// Keep $$ together and expand at most one capture at a time.
var replacementParts = regexp.MustCompile(`\$\$?[^$]*|[^$]+`)

func boundedRegex(literal bool) func(string, string, string) (string, error) {
	return func(expr, s, repl string) (string, error) {
		re, err := regexp.Compile(expr)
		if err != nil {
			return "", err
		}
		if len(repl) > maxTemplateOutput {
			return "", errTemplateTooLong
		}
		expand := !literal && strings.Contains(repl, "$")
		var parts []string
		var matches [][]int
		if expand {
			parts = replacementParts.FindAllString(repl, -1)
			// Bound the capture offsets even for empty matches with many groups.
			limit := min(maxTemplateOutput, 1<<20/(re.NumSubexp()+1))
			matches = re.FindAllStringSubmatchIndex(s, limit+1)
			if len(matches) > limit {
				return "", errors.New("too many regular expression captures")
			}
		} else {
			matches = re.FindAllStringIndex(s, maxTemplateOutput+1)
			if len(matches) > maxTemplateOutput {
				return "", errTooManyMatches
			}
		}
		var out []byte
		last := 0
		for _, m := range matches {
			if len(out)+m[0]-last > maxTemplateOutput {
				return "", errTemplateTooLong
			}
			out = append(out, s[last:m[0]]...)
			last = m[1]
			if !expand {
				if len(out)+len(repl) > maxTemplateOutput {
					return "", errTemplateTooLong
				}
				out = append(out, repl...)
				continue
			}
			for _, part := range parts {
				out = re.ExpandString(out, part, s, m)
				if len(out) > maxTemplateOutput {
					return "", errTemplateTooLong
				}
			}
		}
		if len(out)+len(s)-last > maxTemplateOutput {
			return "", errTemplateTooLong
		}
		return string(append(out, s[last:]...)), nil
	}
}

func titleCase(s string) string {
	prev := ' '
	return strings.Map(func(r rune) rune {
		defer func() { prev = r }()
		if unicode.IsSpace(prev) {
			return unicode.ToTitle(r)
		}
		return r
	}, s)
}

func runeOffset(s string, n int) int {
	if n >= len(s) {
		return len(s)
	}
	for i := range s {
		if n <= 0 {
			return i
		}
		n--
	}
	return len(s)
}

func truncate(n int, s string) string {
	if n >= 0 {
		return s[:runeOffset(s, n)]
	}
	if n <= -len(s) {
		return s
	}
	start := len(s)
	for n < 0 && start > 0 {
		_, size := utf8.DecodeLastRuneInString(s[:start])
		start -= size
		n++
	}
	return s[start:]
}

func substr(start, end int, s string) string {
	if start < 0 {
		return s[:runeOffset(s, end)]
	}
	if end >= 0 && start >= end {
		return ""
	}
	s = s[runeOffset(s, start):]
	if end < 0 {
		return s
	}
	return s[:runeOffset(s, end-start)]
}

func indent(n int, s string) (string, error) {
	pad := strings.Repeat(" ", max(0, min(n, 100)))
	v, err := boundedReplace(s, "\n", "\n"+pad, -1)
	return pad + v, err
}

func align(n int, s string, right bool) string {
	n = max(0, min(n, 1000))
	start, end := 0, len(s)
	for i := 0; i < n; i++ {
		if start == end {
			pad := strings.Repeat(" ", n-i)
			if right {
				return pad + s
			}
			return s + pad
		}
		if right {
			_, size := utf8.DecodeLastRuneInString(s[:end])
			end -= size
		} else {
			_, size := utf8.DecodeRuneInString(s[start:])
			start += size
		}
	}
	if right {
		return s[end:]
	}
	return s[:start]
}

func toFloat(v any) float64 {
	switch n := v.(type) {
	case float64:
		return n
	case int:
		return float64(n)
	case int64:
		return float64(n)
	case string:
		f, _ := strconv.ParseFloat(strings.TrimSpace(n), 64)
		return f
	}
	return 0
}

func toInt(v any) int64 {
	switch n := v.(type) {
	case int:
		return int64(n)
	case int64:
		return n
	case float64:
		return int64(n)
	case string:
		s := strings.TrimSpace(n)
		if i, err := strconv.ParseInt(s, 10, 64); err == nil {
			return i
		}
		f, _ := strconv.ParseFloat(s, 64)
		return int64(f)
	}
	return 0
}
