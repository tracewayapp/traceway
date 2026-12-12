package logquery

import (
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"regexp"
	"slices"
	"strconv"
	"strings"
)

func (s *ParserStage) apply(line string, l *lineLabels) string {
	switch s.Kind {
	case ParserJSON:
		s.json(line, l)
	case ParserLogfmt:
		s.logfmt(line, l)
	case ParserRegexp:
		match := s.regexp.FindStringSubmatch(line)
		if match == nil {
			return line
		}
		for i, name := range s.regexp.SubexpNames() {
			if name != "" {
				l.setParsed(name, match[i])
			}
		}
	case ParserPattern:
		names := s.pattern.names()
		for i, value := range s.pattern.capture(line) {
			l.setParsed(names[i], value)
		}
	case ParserUnpack:
		return unpack(line, l)
	}
	return line
}

func decodeObject(line string) (map[string]any, error) {
	dec := json.NewDecoder(strings.NewReader(line))
	dec.UseNumber()
	var obj map[string]any
	if err := dec.Decode(&obj); err != nil {
		return nil, err
	}
	if obj == nil {
		return nil, errors.New("the line is not a JSON object")
	}
	if strings.TrimSpace(line[dec.InputOffset():]) != "" {
		return nil, errors.New("the line holds more than one JSON value")
	}
	return obj, nil
}

func (s *ParserStage) json(line string, l *lineLabels) {
	obj, err := decodeObject(line)
	if err != nil {
		l.setErr(errJSON, err.Error())
		return
	}
	if len(s.Params) == 0 {
		flattenJSON("", obj, l)
		return
	}
	for _, p := range s.Params {
		if value, ok := lookupJSON(obj, p.path); ok {
			l.setParsed(p.Name, value)
		}
	}
}

// flattenJSON adds every scalar of a JSON object as a label, nested keys joined
// with underscores; arrays are skipped, as Loki does.
func flattenJSON(prefix string, obj map[string]any, l *lineLabels) {
	for _, k := range slices.Sorted(maps.Keys(obj)) {
		v := obj[k]
		name := escapeLabel(k)
		if prefix != "" {
			name = prefix + "_" + name
		}
		switch value := v.(type) {
		case map[string]any:
			flattenJSON(name, value, l)
		case []any, nil:
		default:
			l.setParsed(name, jsonScalar(value))
		}
	}
}

func jsonScalar(v any) string {
	switch value := v.(type) {
	case string:
		return value
	case json.Number:
		return value.String()
	case bool:
		return strconv.FormatBool(value)
	case nil:
		return ""
	}
	raw, _ := json.Marshal(v)
	return string(raw)
}

type jsonPathPart struct {
	key   string
	index int
	isIdx bool
}

// parseJSONPath reads the field expressions of | json label="expr": dotted keys,
// ["quoted keys"] and [array indexes].
func parseJSONPath(expr string) ([]jsonPathPart, error) {
	var parts []jsonPathPart
	i := 0
	for i < len(expr) {
		switch expr[i] {
		case '.':
			i++
		case '[':
			if i+1 < len(expr) && expr[i+1] == '"' {
				end, key, err := lexQuoted(expr, i+1)
				if err != nil || end >= len(expr) || expr[end] != ']' {
					return nil, errors.New("invalid quoted key")
				}
				parts = append(parts, jsonPathPart{key: key})
				i = end + 1
				continue
			}
			end := strings.IndexByte(expr[i:], ']')
			if end < 0 {
				return nil, errors.New("unclosed [")
			}
			inner := expr[i+1 : i+end]
			i += end + 1
			n, err := strconv.Atoi(inner)
			if err != nil || n < 0 {
				return nil, fmt.Errorf("invalid index [%s]", inner)
			}
			parts = append(parts, jsonPathPart{index: n, isIdx: true})
		default:
			start := i
			for i < len(expr) && expr[i] != '.' && expr[i] != '[' {
				i++
			}
			parts = append(parts, jsonPathPart{key: expr[start:i]})
		}
	}
	if len(parts) == 0 {
		return nil, errors.New("empty expression")
	}
	return parts, nil
}

func lookupJSON(v any, path []jsonPathPart) (string, bool) {
	for _, part := range path {
		switch node := v.(type) {
		case map[string]any:
			if part.isIdx {
				return "", false
			}
			next, ok := node[part.key]
			if !ok {
				return "", false
			}
			v = next
		case []any:
			if !part.isIdx || part.index >= len(node) {
				return "", false
			}
			v = node[part.index]
		default:
			return "", false
		}
	}
	return jsonScalar(v), true
}

func unpack(line string, l *lineLabels) string {
	obj, err := decodeObject(line)
	if err != nil {
		l.setErr(errJSON, err.Error())
		return line
	}
	for _, k := range slices.Sorted(maps.Keys(obj)) {
		v := obj[k]
		s, ok := v.(string)
		if !ok {
			continue
		}
		if k == "_entry" {
			line = s
			continue
		}
		l.setParsed(escapeLabel(k), s)
	}
	return line
}

type logfmtPair struct{ key, value string }

func (s *ParserStage) logfmt(line string, l *lineLabels) {
	pairs, err := parseLogfmt(line, s.Strict)
	if err != nil {
		l.setErr(errLogfmt, err.Error())
	}
	if len(s.Params) == 0 {
		for _, p := range pairs {
			if p.value == "" && !s.KeepEmpty {
				continue
			}
			l.setParsed(escapeLabel(p.key), p.value)
		}
		return
	}
	for _, param := range s.Params {
		for _, p := range pairs {
			if p.key == param.Expr {
				l.setParsed(param.Name, p.value)
			}
		}
	}
}

// parseLogfmt reads key=value pairs. Outside strict mode a malformed pair is
// skipped, and the pairs read up to it and after it are kept.
func parseLogfmt(line string, strict bool) ([]logfmtPair, error) {
	var pairs []logfmtPair
	i := 0
	for i < len(line) {
		for i < len(line) && line[i] <= ' ' {
			i++
		}
		if i >= len(line) {
			break
		}
		start := i
		for i < len(line) && line[i] != '=' && line[i] > ' ' && line[i] != '"' {
			i++
		}
		key := line[start:i]
		if key == "" || i < len(line) && line[i] == '"' {
			if strict {
				return pairs, fmt.Errorf("unexpected character at position %d", i)
			}
			for i < len(line) && line[i] > ' ' {
				i++
			}
			continue
		}
		if i >= len(line) || line[i] <= ' ' {
			pairs = append(pairs, logfmtPair{key: key})
			continue
		}
		i++
		if i < len(line) && line[i] == '"' {
			end := i + 1
			for end < len(line) && line[end] != '"' {
				if line[end] == '\\' {
					end++
				}
				end++
			}
			if end >= len(line) {
				if strict {
					return pairs, fmt.Errorf("unterminated quoted value for %s", key)
				}
				break
			}
			value, err := strconv.Unquote(line[i : end+1])
			i = end + 1
			if err != nil {
				if strict {
					return pairs, fmt.Errorf("invalid quoted value for %s: %w", key, err)
				}
				continue
			}
			pairs = append(pairs, logfmtPair{key: key, value: value})
			continue
		}
		vstart := i
		for i < len(line) && line[i] > ' ' {
			i++
		}
		pairs = append(pairs, logfmtPair{key: key, value: line[vstart:i]})
	}
	return pairs, nil
}

var ansiRe = regexp.MustCompile(`\x1b\[[0-9;?]*[ -/]*[@-~]`)

func decolorize(line string) string {
	if !strings.Contains(line, "\x1b") {
		return line
	}
	return ansiRe.ReplaceAllString(line, "")
}

// pattern is a Loki pattern expression: literal text and <name> or <_> captures.
type pattern struct {
	parts []patternPart
}

type patternPart struct {
	literal string
	capture string
	isCap   bool
}

func parsePattern(s string) (*pattern, error) {
	p := &pattern{}
	var lit strings.Builder
	seen := map[string]bool{}
	for i := 0; i < len(s); {
		if s[i] == '<' {
			end := strings.IndexByte(s[i:], '>')
			if end > 1 {
				name := s[i+1 : i+end]
				if name == "_" || validLabelName(name) {
					if lit.Len() > 0 {
						p.parts = append(p.parts, patternPart{literal: lit.String()})
						lit.Reset()
					}
					if n := len(p.parts); n > 0 && p.parts[n-1].isCap {
						return nil, errors.New("two captures must be separated by literal text")
					}
					if name != "_" {
						if seen[name] {
							return nil, fmt.Errorf("the capture <%s> appears twice", name)
						}
						seen[name] = true
					}
					p.parts = append(p.parts, patternPart{capture: name, isCap: true})
					i += end + 1
					continue
				}
			}
		}
		lit.WriteByte(s[i])
		i++
	}
	if lit.Len() > 0 {
		p.parts = append(p.parts, patternPart{literal: lit.String()})
	}
	if len(p.parts) == 0 {
		return nil, errors.New("the pattern is empty")
	}
	return p, nil
}

func (p *pattern) names() []string {
	var names []string
	for _, part := range p.parts {
		if part.isCap && part.capture != "_" {
			names = append(names, part.capture)
		}
	}
	return names
}

// capture matches a line the way Loki's pattern parser does: a leading literal
// must start the line, each capture runs to the next literal, and a literal that
// is missing ends the match with the capture before it taking the rest.
func (p *pattern) capture(line string) []string {
	parts := p.parts
	if !parts[0].isCap {
		if !strings.HasPrefix(line, parts[0].literal) {
			return nil
		}
		line = line[len(parts[0].literal):]
		parts = parts[1:]
	}
	var out []string
	for len(parts) > 0 {
		c := parts[0]
		if len(parts) == 1 {
			if c.capture != "_" {
				out = append(out, line)
			}
			return out
		}
		lit := parts[1].literal
		parts = parts[2:]
		i := strings.Index(line, lit)
		if i < 0 {
			if c.capture != "_" {
				out = append(out, line)
			}
			return out
		}
		if c.capture != "_" {
			out = append(out, line[:i])
		}
		line = line[i+len(lit):]
	}
	return out
}

// matches reports whether a whole line fits the pattern, for the |> filter.
func (p *pattern) matches(line string) bool {
	parts := p.parts
	if !parts[0].isCap {
		if !strings.HasPrefix(line, parts[0].literal) {
			return false
		}
		line = line[len(parts[0].literal):]
		parts = parts[1:]
	}
	for len(parts) > 0 {
		if len(parts) == 1 {
			// A trailing capture takes the rest of the line.
			return true
		}
		lit := parts[1].literal
		parts = parts[2:]
		if len(parts) == 0 {
			return strings.HasSuffix(line, lit)
		}
		i := strings.Index(line, lit)
		if i < 0 {
			return false
		}
		line = line[i+len(lit):]
	}
	return line == ""
}
