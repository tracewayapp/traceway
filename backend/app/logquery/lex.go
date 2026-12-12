package logquery

import (
	"fmt"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"
)

type tokenKind int

const (
	tokEOF tokenKind = iota
	tokIdent
	tokString
	// tokNumber is a number, possibly followed by a unit (5m, 1.5s, 10KB): the
	// parser decides from where it stands whether the unit is a duration or a size.
	tokNumber
	tokPunct
)

type token struct {
	kind tokenKind
	// text is the token as written, except for a string, whose text is its value.
	text string
	pos  int
	end  int
}

func (t token) is(punct string) bool { return t.kind == tokPunct && t.text == punct }

func (t token) isIdent(name string) bool { return t.kind == tokIdent && t.text == name }

func (t token) String() string {
	switch t.kind {
	case tokEOF:
		return "end of query"
	case tokString:
		return strconv.Quote(t.text)
	}
	return strconv.Quote(t.text)
}

// The punctuation LogQL uses, longest first so that |= wins over |.
var puncts = []string{
	"|=", "|~", "|>", "!=", "!~", "!>", "=~", "==", ">=", "<=",
	"{", "}", "(", ")", "[", "]", ",", "=", "|", ">", "<", "+", "-", "*", "/", "%", "^",
	// Only PromQL around range aggregations uses these; its parser judges them.
	":", "@",
}

type ParseError struct {
	Pos int
	Msg string
}

func (e *ParseError) Error() string {
	return fmt.Sprintf("parse error at position %d: %s", e.Pos+1, e.Msg)
}

func errAt(pos int, format string, args ...any) *ParseError {
	return &ParseError{Pos: pos, Msg: fmt.Sprintf(format, args...)}
}

func lex(input string) ([]token, error) {
	var tokens []token
	i := 0
	for i < len(input) {
		c := input[i]
		switch {
		case c == ' ' || c == '\t' || c == '\n' || c == '\r':
			i++
		case c == '#':
			for i < len(input) && input[i] != '\n' {
				i++
			}
		case c == '"':
			end, value, err := lexQuoted(input, i)
			if err != nil {
				return nil, err
			}
			tokens = append(tokens, token{kind: tokString, text: value, pos: i, end: end})
			i = end
		case c == '`':
			end := strings.IndexByte(input[i+1:], '`')
			if end < 0 {
				return nil, errAt(i, "unterminated raw string")
			}
			tokens = append(tokens, token{kind: tokString, text: input[i+1 : i+1+end], pos: i, end: i + end + 2})
			i += end + 2
		case c >= '0' && c <= '9' || c == '.' && i+1 < len(input) && input[i+1] >= '0' && input[i+1] <= '9':
			start := i
			for i < len(input) && (isAlnum(input[i]) || input[i] == '.') {
				// An exponent's sign belongs to the number: 1e-3.
				if (input[i] == 'e' || input[i] == 'E') && i+1 < len(input) && (input[i+1] == '-' || input[i+1] == '+') && isAllDigits(input[start:i]) {
					i += 2
					continue
				}
				i++
			}
			if strings.HasPrefix(input[i:], "µs") || strings.HasPrefix(input[i:], "μs") {
				i += len("µs")
			}
			tokens = append(tokens, token{kind: tokNumber, text: input[start:i], pos: start, end: i})
		case c == '_' || c < utf8.RuneSelf && unicode.IsLetter(rune(c)):
			start := i
			for i < len(input) && (isAlnum(input[i]) || input[i] == '_' || input[i] == ':') {
				i++
			}
			tokens = append(tokens, token{kind: tokIdent, text: input[start:i], pos: start, end: i})
		case c == '$':
			return nil, errAt(i, "%s is a variable the client should have replaced", variableAt(input, i))
		default:
			matched := false
			for _, p := range puncts {
				if strings.HasPrefix(input[i:], p) {
					tokens = append(tokens, token{kind: tokPunct, text: p, pos: i, end: i + len(p)})
					i += len(p)
					matched = true
					break
				}
			}
			if !matched {
				r, _ := utf8.DecodeRuneInString(input[i:])
				return nil, errAt(i, "unexpected character %q", r)
			}
		}
	}
	return append(tokens, token{kind: tokEOF, pos: len(input), end: len(input)}), nil
}

func variableAt(input string, i int) string {
	end := i + 1
	for end < len(input) && (isAlnum(input[end]) || input[end] == '_') {
		end++
	}
	return input[i:end]
}

func lexQuoted(input string, start int) (int, string, error) {
	i := start + 1
	for i < len(input) {
		switch input[i] {
		case '\\':
			i += 2
			continue
		case '"':
			value, err := strconv.Unquote(input[start : i+1])
			if err != nil {
				return 0, "", errAt(start, "invalid string %s: %v", input[start:i+1], err)
			}
			return i + 1, value, nil
		case '\n':
			return 0, "", errAt(start, "unterminated string")
		}
		i++
	}
	return 0, "", errAt(start, "unterminated string")
}

func isAlnum(c byte) bool {
	return c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
}

func isAllDigits(s string) bool {
	for i := 0; i < len(s); i++ {
		if (s[i] < '0' || s[i] > '9') && s[i] != '.' {
			return false
		}
	}
	return s != ""
}
