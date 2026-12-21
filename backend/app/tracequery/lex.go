package tracequery

import (
	"fmt"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/prometheus/common/model"
)

type tokenKind int

const (
	tEOF tokenKind = iota
	tIdent
	tAttr
	tString
	tInt
	tMinMagnitude // 1<<63 is valid only after unary minus.
	tFloat
	tDuration
	tOp
)

type token struct {
	kind tokenKind
	text string
	pos  int
	// For tAttr: the scope written before the name ("" when unscoped) and
	// whether a colon made it an intrinsic.
	scope     string
	intrinsic bool
	str       string
	i         int64
	f         float64
}

func (t token) is(op string) bool { return t.kind == tOp && t.text == op }

func (t token) isIdent(name string) bool { return t.kind == tIdent && t.text == name }

// Longest first, so that a prefix is never taken for the whole operator.
var operators = []string{
	"!>>", "!<<", "&>>", "&<<",
	">>", "<<", ">=", "<=", "!=", "=~", "!~", "&&", "||", "!>", "!<", "&>", "&<", "&~",
	"=", ">", "<", "!", "~", "{", "}", "(", ")", "[", "]", ",", "|", "+", "-", "*", "/", "%", "^",
}

// The scopes an attribute may name before a dot, and before a colon an intrinsic.
var attributeScopes = map[string]bool{"span": true, "resource": true, "event": true, "link": true, "instrumentation": true}

var intrinsicScopes = map[string]bool{"span": true, "trace": true, "event": true, "link": true, "instrumentation": true}

// isAttributeRune is what an attribute name may hold, as in Tempo: anything but
// space and the characters that end an expression.
func isAttributeRune(r rune) bool {
	return !unicode.IsSpace(r) && !strings.ContainsRune(`{}()=~!<>&|^,"`, r)
}

func lex(query string) ([]token, error) {
	var tokens []token
	i := 0
	for {
		for i < len(query) {
			r, size := utf8.DecodeRuneInString(query[i:])
			if !unicode.IsSpace(r) {
				break
			}
			i += size
		}
		if i >= len(query) {
			return append(tokens, token{kind: tEOF, pos: i}), nil
		}
		start := i
		c := query[i]
		switch {
		case c == '"' || c == '`':
			s, n, err := lexString(query[i:])
			if err != nil {
				return nil, fmt.Errorf("at position %d: %w", start, err)
			}
			tokens = append(tokens, token{kind: tString, text: query[i : i+n], str: s, pos: start})
			i += n
		case c >= '0' && c <= '9', c == '.' && startsDecimal(query[i:]):
			tok, n, err := lexNumber(query[i:])
			if err != nil {
				return nil, fmt.Errorf("at position %d: %w", start, err)
			}
			tok.pos = start
			tokens = append(tokens, tok)
			i += n
		case c == '.':
			name, n, err := lexAttributeName(query[i+1:])
			if err != nil || name == "" {
				return nil, fmt.Errorf("at position %d: an attribute name must follow the dot", start)
			}
			tokens = append(tokens, token{kind: tAttr, text: query[i : i+1+n], str: name, pos: start})
			i += 1 + n
		case c == '_' || c < utf8.RuneSelf && unicode.IsLetter(rune(c)):
			j := i
			for j < len(query) && (query[j] == '_' || isASCIILetter(query[j]) || query[j] >= '0' && query[j] <= '9') {
				j++
			}
			word := query[i:j]
			switch {
			case word == "parent" && j < len(query) && query[j] == '.':
				// Tempo parses parent. attributes but does not evaluate them.
				return nil, fmt.Errorf("at position %d: parent. attributes are not supported in TraceQL; relate spans with the structural operators, such as { ... } > { ... }", start)
			case j < len(query) && query[j] == '.' && attributeScopes[word]:
				name, n, err := lexAttributeName(query[j+1:])
				if err != nil || name == "" {
					return nil, fmt.Errorf("at position %d: an attribute name must follow %q", start, word+".")
				}
				tokens = append(tokens, token{kind: tAttr, text: query[i : j+1+n], scope: word, str: name, pos: start})
				i = j + 1 + n
			case j < len(query) && query[j] == ':' && intrinsicScopes[word]:
				k := j + 1
				for k < len(query) && (isASCIILetter(query[k]) || query[k] >= '0' && query[k] <= '9' || query[k] == '_') {
					k++
				}
				if k == j+1 {
					return nil, fmt.Errorf("at position %d: an intrinsic name must follow %q", start, word+":")
				}
				tokens = append(tokens, token{kind: tAttr, text: query[i:k], scope: word, str: query[j+1 : k], intrinsic: true, pos: start})
				i = k
			default:
				tokens = append(tokens, token{kind: tIdent, text: word, pos: start})
				i = j
			}
		default:
			op := ""
			for _, candidate := range operators {
				if strings.HasPrefix(query[i:], candidate) {
					op = candidate
					break
				}
			}
			if op == "" {
				r, _ := utf8.DecodeRuneInString(query[i:])
				return nil, fmt.Errorf("at position %d: unexpected character %q", start, r)
			}
			tokens = append(tokens, token{kind: tOp, text: op, pos: start})
			i += len(op)
		}
	}
}

func isASCIILetter(c byte) bool { return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' }

// lexAttributeName reads an attribute name: a quoted string, or the attribute
// characters up to the first that ends it.
func lexAttributeName(s string) (string, int, error) {
	if s != "" && s[0] == '"' {
		return lexString(s)
	}
	n := 0
	for n < len(s) {
		r, size := utf8.DecodeRuneInString(s[n:])
		if !isAttributeRune(r) {
			break
		}
		n += size
	}
	return s[:n], n, nil
}

func lexString(s string) (string, int, error) {
	quote := s[0]
	for i := 1; i < len(s); i++ {
		switch s[i] {
		case '\\':
			if quote == '"' {
				i++
			}
		case quote:
			if quote == '`' {
				return s[1:i], i + 1, nil
			}
			value, err := strconv.Unquote(s[:i+1])
			if err != nil {
				return "", 0, fmt.Errorf("invalid string %s", s[:i+1])
			}
			return value, i + 1, nil
		}
	}
	return "", 0, fmt.Errorf("unterminated string")
}

func startsDecimal(s string) bool {
	if len(s) < 2 || s[1] < '0' || s[1] > '9' {
		return false
	}
	_, n, err := lexNumber(s)
	if err != nil {
		return false
	}
	if n == len(s) {
		return true
	}
	r, _ := utf8.DecodeRuneInString(s[n:])
	return !isAttributeRune(r) || strings.ContainsRune("+-*/%", r)
}

func lexNumber(s string) (token, int, error) {
	n := 0
	for n < len(s) && (s[n] >= '0' && s[n] <= '9' || s[n] == '.' || s[n] == '_') {
		n++
	}
	if n < len(s) && (s[n] == 'e' || s[n] == 'E') && n+1 < len(s) && (s[n+1] >= '0' && s[n+1] <= '9' || (s[n+1] == '-' || s[n+1] == '+') && n+2 < len(s) && s[n+2] >= '0' && s[n+2] <= '9') {
		n += 2
		for n < len(s) && s[n] >= '0' && s[n] <= '9' {
			n++
		}
	} else if n < len(s) && (isASCIILetter(s[n]) || strings.HasPrefix(s[n:], "µ")) {
		// A duration: digits and units, such as 1h30m or 1.5s.
		for n < len(s) {
			r, size := utf8.DecodeRuneInString(s[n:])
			unit := r == 'µ' || r < utf8.RuneSelf && (isASCIILetter(byte(r)) || r >= '0' && r <= '9' || r == '.')
			if !unit {
				break
			}
			n += size
		}
		d, err := time.ParseDuration(s[:n])
		if err != nil {
			// Prometheus additionally understands Tempo's d, w and y units.
			extended, err := model.ParseDuration(s[:n])
			if err != nil {
				return token{}, 0, fmt.Errorf("invalid duration %q", s[:n])
			}
			d = time.Duration(extended)
		}
		return token{kind: tDuration, text: s[:n], i: int64(d)}, n, nil
	}
	text := s[:n]
	clean := strings.ReplaceAll(text, "_", "")
	if !strings.ContainsAny(text, ".eE") {
		v, err := strconv.ParseUint(clean, 10, 64)
		if err != nil || v > 1<<63 {
			return token{}, 0, fmt.Errorf("integer %q out of range", text)
		}
		if v == 1<<63 {
			return token{kind: tMinMagnitude, text: text}, n, nil
		}
		return token{kind: tInt, text: text, i: int64(v)}, n, nil
	}
	f, err := strconv.ParseFloat(clean, 64)
	if err != nil {
		return token{}, 0, fmt.Errorf("invalid number %q", text)
	}
	return token{kind: tFloat, text: text, f: f}, n, nil
}
