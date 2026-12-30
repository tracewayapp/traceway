package scopes

import (
	"bytes"
	"cmp"
	"errors"
	"slices"
	"unicode/utf8"
)

// A parse tree has where each function starts, ends and is named, but a parser recurses, and Go ends
// the process when a goroutine's stack overflows: no recover sees it. This scan keeps its own stack
// instead. It is a port of oxc-shim/src/scopes.rs, name for name: change both together, as an index
// one of them wrote is read by servers with the other.

var errNotScanned = errors.New("the bundle is not JavaScript or nests too deep")

func parseScan(bundle []byte) ([]Transition, error) {
	if !utf8.Valid(bundle) {
		return nil, errors.New("the bundle is not valid utf-8")
	}
	raw, ok := scan(bundle)
	if !ok {
		return nil, errNotScanned
	}
	return scopesFromRaw(string(bundle), raw), nil
}

type tokKind uint8

const (
	tokStart tokKind = iota
	tokWord
	// A word that wants an expression after it: `return`, `typeof`, `case`.
	tokOperator
	// `else`, `do`, `try`, `finally`, `export`: a statement follows.
	tokClause
	tokDefault
	// `if`, `for`, `while`, `with`, `switch`, `catch`: a parenthesis follows.
	tokControl
	tokValue
	tokArrow
	tokDot
	tokPunct
	// `)`, with what its `(` was.
	tokClose
	// `}`, and whether a statement ended with it.
	tokBrace
	// The `:` of a label or a `case`.
	tokLabel
)

type tok struct {
	kind      tokKind
	punct     byte
	role      role
	statement bool
}

func punct(c byte) tok {
	return tok{kind: tokPunct, punct: c}
}

type roleKind uint8

const (
	rolePlain roleKind = iota
	roleControl
	roleParams
)

type role struct {
	kind      roleKind
	scope     int
	statement bool
}

type levelKind uint8

const (
	kindParen levelKind = iota
	kindBracket
	// Statements: the scope that ends here, and whether a statement does.
	kindBlock
	kindObject
	kindClass
	kindTemplate
)

const noScope = -1

type kind struct {
	kind      levelKind
	role      role
	begin     uint32
	scope     int
	statement bool
}

type level struct {
	kind    kind
	ternary uint32
	// In an object or a class: still reading a member's name.
	key bool
	// In a class: reading the value of a field.
	value bool
	// Expression bodies of arrow functions, with the ternaries open when each began.
	arrows  []openArrow
	classes []openScope
}

type openArrow struct {
	scope   int
	ternary uint32
}

type openScope struct {
	scope     int
	statement bool
}

func newLevel(k kind) level {
	return level{kind: k, key: k.kind == kindObject || k.kind == kindClass}
}

type scanner struct {
	src    []byte
	at     int
	out    []rawScope
	levels []level
	prev   tok
	// The previous token's start and end, and the start of what an arrow after it begins with.
	prevStart, prevEnd, params uint32
	// An `async` that may belong to the token after it, and whether it began a statement.
	async          bool
	asyncAt        uint32
	asyncStatement bool
	// A `function` or `class` whose name or parameters have not come yet.
	hasFunction bool
	function    openScope
	class       int
	// How many functions and classes have not ended yet.
	unfinished int
	// The source is not JavaScript, or nests too deep.
	refused bool
}

// Far deeper than bundles nest, and deeper than the parsers read that this scan replaced.
const maxDepth = 10_000

func isWord(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || isDigit(c) ||
		c == '_' || c == '$' || c == '\\' || c == '#' || c >= 0x80
}

func isDigit(c byte) bool {
	return c >= '0' && c <= '9'
}

// scan finds the functions and classes in the order they start. It answers false when brackets do
// not match or nest too deep, or when a literal, a comment, a bracket or a function never ends.
func scan(src []byte) ([]rawScope, bool) {
	s := scanner{
		src:    src,
		levels: []level{newLevel(kind{kind: kindBlock, scope: noScope, statement: true})},
		class:  noScope,
	}
	if s.startsWith("#!") {
		s.line()
	}
	s.run()
	// An arrow function is found at its `=>`, after the functions among its parameters.
	slices.SortStableFunc(s.out, func(a, b rawScope) int { return cmp.Compare(a.start, b.start) })
	return s.out, !s.refused
}

func (s *scanner) peek(n int) byte {
	if s.at+n < len(s.src) {
		return s.src[s.at+n]
	}
	return 0
}

func (s *scanner) startsWith(what string) bool {
	return len(s.src)-s.at >= len(what) && string(s.src[s.at:s.at+len(what)]) == what
}

func (s *scanner) line() {
	for s.at < len(s.src) && s.src[s.at] != '\n' && s.src[s.at] != '\r' {
		s.at++
	}
}

func (s *scanner) top() *level {
	return &s.levels[len(s.levels)-1]
}

// blank skips blanks and comments; whether a line ended among them.
func (s *scanner) blank() bool {
	newline := false
	for {
		c := s.peek(0)
		switch {
		case c == ' ' || c == '\t' || c == '\v' || c == '\f':
			s.at++
		case c == '\n' || c == '\r':
			newline = true
			s.at++
		case c == '/' && s.peek(1) == '/':
			s.line()
		case c == '/' && s.peek(1) == '*':
			s.at += 2
			body := s.src[min(s.at, len(s.src)):]
			end := bytes.Index(body, []byte("*/"))
			if end < 0 {
				s.refused = true
				end = len(body)
			}
			newline = newline || bytes.IndexByte(body[:end], '\n') >= 0
			s.at = min(s.at+end+2, len(s.src))
		case c == 0xc2 && s.peek(1) == 0xa0:
			s.at += 2
		case c == 0xe2 && s.peek(1) == 0x80 && (s.peek(2) == 0xa8 || s.peek(2) == 0xa9):
			newline = true
			s.at += 3
		case c == 0xef && s.peek(1) == 0xbb && s.peek(2) == 0xbf:
			s.at += 3
		default:
			return newline
		}
	}
}

func (s *scanner) open(start, name uint32) int {
	s.out = append(s.out, rawScope{start: start, end: uint32(len(s.src)), namePos: name})
	s.unfinished++
	return len(s.out) - 1
}

func (s *scanner) finish(scope int, end uint32) {
	s.out[scope].end = end
	s.unfinished--
}

// endArrows ends the arrow functions of this level that began with at least `ternary` ternaries open.
func (s *scanner) endArrows(ternary uint32) {
	top := s.top()
	for n := len(top.arrows); n > 0 && top.arrows[n-1].ternary >= ternary; n-- {
		s.finish(top.arrows[n-1].scope, s.prevEnd)
		top.arrows = top.arrows[:n-1]
	}
}

func (s *scanner) endsExpression() bool {
	switch s.prev.kind {
	case tokWord, tokValue, tokClose, tokBrace:
		return true
	case tokPunct:
		return s.prev.punct == ']' || s.prev.punct == '+'
	}
	return false
}

// statement tells whether a statement may begin after the previous token.
func (s *scanner) statement(newline bool) bool {
	if s.top().kind.kind != kindBlock {
		return false
	}
	switch s.prev.kind {
	case tokStart, tokClause, tokDefault, tokLabel, tokBrace:
		return true
	case tokClose:
		if s.prev.role.kind == roleControl {
			return true
		}
	case tokPunct:
		if s.prev.punct == '{' || s.prev.punct == ';' {
			return true
		}
	}
	return newline && s.endsExpression()
}

func (s *scanner) regexFollows() bool {
	switch s.prev.kind {
	case tokWord, tokValue, tokDot:
		return false
	case tokClose:
		return s.prev.role.kind == roleControl
	case tokBrace:
		return s.prev.statement
	case tokPunct:
		return s.prev.punct != ']' && s.prev.punct != '+'
	}
	return true
}

func (s *scanner) string(quote byte) {
	for s.at++; s.at < len(s.src); s.at++ {
		switch s.src[s.at] {
		case '\\':
			if s.startsWith("\\\r\n") {
				s.at++
			}
			s.at++
		case '\n', '\r':
			s.refused = true
			return
		case quote:
			s.at++
			return
		}
	}
	s.refused = true
}

func (s *scanner) regex() {
	class := false
	for s.at++; s.at < len(s.src); s.at++ {
		switch s.src[s.at] {
		case '\\':
			s.at++
		case '[':
			class = true
		case ']':
			class = false
		case '/':
			if !class {
				for s.at++; isWord(s.peek(0)); s.at++ {
				}
				return
			}
		case '\n', '\r':
			s.refused = true
			return
		}
	}
	s.refused = true
}

// template reads the rest of a template literal; false when it stopped at a `${`.
func (s *scanner) template() bool {
	for ; s.at < len(s.src); s.at++ {
		switch s.src[s.at] {
		case '\\':
			s.at++
		case '`':
			s.at++
			return true
		case '$':
			if s.peek(1) == '{' {
				s.at += 2
				return false
			}
		}
	}
	s.refused = true
	return true
}

func (s *scanner) number() {
	hex := s.peek(0) == '0' && (s.peek(1) == 'x' || s.peek(1) == 'X')
	for {
		c := s.peek(0)
		s.at++
		if !hex && (c == 'e' || c == 'E') && (s.peek(0) == '+' || s.peek(0) == '-') {
			s.at++
		}
		next := s.peek(0)
		if !(next >= 'a' && next <= 'z' || next >= 'A' && next <= 'Z' || isDigit(next) || next == '_' || next == '.') {
			return
		}
	}
}

func (s *scanner) run() {
	for {
		newline := s.blank()
		s.refused = s.refused || len(s.levels)+s.unfinished > maxDepth
		if s.refused || s.at >= len(s.src) {
			break
		}
		start := uint32(s.at)
		c := s.src[s.at]
		if top := s.top(); newline &&
			(top.kind.kind == kindBlock || top.kind.kind == kindClass) &&
			s.endsExpression() &&
			s.breaksLine(c) {
			s.endArrows(0)
			top.ternary = 0
			top.key = top.kind.kind == kindClass
			top.value = false
		}
		wasAsync := s.async && !newline
		s.async = false
		next := s.token(c, start, newline, wasAsync)
		s.prev = next
		s.prevStart = start
		s.prevEnd = uint32(s.at)
	}
	s.endArrows(0)
	s.refused = s.refused || len(s.levels) > 1 || s.unfinished > 0
}

// breaksLine tells whether a line break before this token ends the statement it follows.
func (s *scanner) breaksLine(c byte) bool {
	switch c {
	case '"', '\'', '{', '}', '!', '~', '@':
		return s.peek(1) != '='
	case '+', '-':
		return s.peek(1) == c
	}
	if isWord(c) {
		text := string(s.src[s.at:s.wordEnd()])
		return text != "in" && text != "instanceof"
	}
	return false
}

func (s *scanner) wordEnd() int {
	rest := s.src[s.at:]
	n := 0
	for n < len(rest) && isWord(rest[n]) {
		// Line separators, a no-break space and a byte order mark end a word.
		if c := rest[n]; c == 0xc2 || c == 0xe2 || c == 0xef {
			if r, _ := utf8.DecodeRune(rest[n:]); r == '\u00a0' || r == '\u2028' || r == '\u2029' || r == '\ufeff' {
				break
			}
		}
		if rest[n] == '\\' && bytes.HasPrefix(rest[n:], []byte(`\u{`)) {
			if i := bytes.IndexByte(rest[n:], '}'); i >= 0 {
				n += i
			}
		}
		n++
	}
	return s.at + max(n, 1)
}

func (s *scanner) token(c byte, start uint32, newline, wasAsync bool) tok {
	switch {
	case c == '"' || c == '\'':
		s.string(c)
		return tok{kind: tokValue}
	case c == '`':
		s.at++
		if s.template() {
			return tok{kind: tokValue}
		}
		s.levels = append(s.levels, newLevel(kind{kind: kindTemplate}))
		return punct('(')
	case isDigit(c) || c == '.' && isDigit(s.peek(1)):
		s.number()
		return tok{kind: tokValue}
	case c == '.':
		if s.startsWith("...") {
			s.at += 3
			if s.top().kind.kind == kindObject {
				s.top().key = false
			}
			return punct('.')
		}
		s.at++
		return tok{kind: tokDot}
	case c == '/' && s.regexFollows():
		s.regex()
		return tok{kind: tokValue}
	case isWord(c):
		return s.word(start, newline, wasAsync)
	}
	return s.punct(c, start, newline, wasAsync)
}

func (s *scanner) word(start uint32, newline, wasAsync bool) tok {
	end := s.wordEnd()
	text := string(s.src[s.at:end])
	s.at = end
	renamed := s.prev.kind == tokWord && string(s.src[s.prevStart:s.prevEnd]) == "as"
	if s.prev.kind == tokDot || s.top().key || renamed {
		if text == "static" && s.top().key && s.prev.kind != tokDot {
			return tok{kind: tokClause}
		}
		return tok{kind: tokWord}
	}
	if s.hasFunction {
		s.out[s.function.scope].namePos = start
		return tok{kind: tokWord}
	}
	class := s.class
	s.class = noScope
	if class != noScope && text != "extends" {
		s.out[class].namePos = start
		return tok{kind: tokWord}
	}
	s.params = start
	switch text {
	case "function":
		begin, statement := start, false
		if wasAsync {
			begin, statement = s.asyncAt, s.asyncStatement
		} else {
			statement = s.statement(newline)
		}
		s.function = openScope{s.open(begin, begin), statement}
		s.hasFunction = true
		return tok{kind: tokWord}
	case "class":
		statement := s.statement(newline)
		scope := s.open(start, start)
		s.top().classes = append(s.top().classes, openScope{scope, statement})
		s.class = scope
		return tok{kind: tokWord}
	case "async":
		s.asyncStatement = s.statement(newline)
		s.async, s.asyncAt = true, start
		return tok{kind: tokWord}
	case "return", "typeof", "instanceof", "in", "new", "delete", "void",
		"throw", "case", "yield", "extends":
		return tok{kind: tokOperator}
	case "await":
		if s.prev.kind == tokControl {
			return tok{kind: tokControl}
		}
		return tok{kind: tokOperator}
	case "of":
		if k := s.top().kind; k.kind == kindParen && k.role.kind == roleControl {
			return tok{kind: tokOperator}
		}
	case "else", "do", "try", "finally", "export":
		return tok{kind: tokClause}
	case "default":
		return tok{kind: tokDefault}
	case "if", "for", "while", "with", "switch", "catch":
		return tok{kind: tokControl}
	}
	if wasAsync {
		s.params = s.asyncAt
	}
	return tok{kind: tokWord}
}

func (s *scanner) punct(c byte, start uint32, newline, wasAsync bool) tok {
	s.at++
	top := s.top()
	key := top.key
	switch c {
	case '(':
		begin := start
		r := role{kind: rolePlain}
		if s.hasFunction {
			s.hasFunction = false
			r = role{roleParams, s.function.scope, s.function.statement}
		} else if key {
			top.key = false
			r = role{roleParams, s.open(start, start), false}
		} else if s.prev.kind == tokControl {
			r = role{kind: roleControl}
		} else if wasAsync {
			begin = s.asyncAt
		}
		s.levels = append(s.levels, newLevel(kind{kind: kindParen, role: r, begin: begin}))
		return punct('(')
	case '[':
		s.levels = append(s.levels, newLevel(kind{kind: kindBracket}))
		return punct('(')
	case '{':
		k := s.brace(newline)
		s.levels = append(s.levels, newLevel(k))
		if k.kind == kindBlock {
			return punct('{')
		}
		return punct('(')
	case ')', ']', '}':
		return s.close(c)
	case ',':
		s.endArrows(0)
		top.ternary = 0
		top.key = top.kind.kind == kindObject
		return punct(',')
	case ';':
		s.endArrows(0)
		top.ternary = 0
		top.classes = top.classes[:0]
		top.key = top.kind.kind == kindClass
		top.value = false
		return punct(';')
	case '=':
		if s.peek(0) == '>' {
			s.at++
			switch s.prev.kind {
			case tokWord, tokOperator, tokClose:
			default:
				// Without parameters it is no function. All of a row of them would begin at one place.
				s.refused = true
			}
			scope := s.open(s.params, s.params)
			top.arrows = append(top.arrows, openArrow{scope, top.ternary})
			return tok{kind: tokArrow}
		}
		top.key = false
		top.value = top.kind.kind == kindClass
		return punct('=')
	case '?':
		if s.peek(0) == '.' && !isDigit(s.peek(1)) {
			s.at++
			return tok{kind: tokDot}
		}
		if s.peek(0) == '?' {
			s.at++
		} else {
			top.ternary++
		}
		return punct('?')
	case ':':
		if key {
			top.key = false
			return punct(':')
		}
		open := top.ternary
		s.endArrows(open)
		if open > 0 {
			top.ternary--
			return punct(':')
		}
		return tok{kind: tokLabel}
	case '+', '-':
		if s.peek(0) == c {
			s.at++
			// After an operand it is a postfix, which ends the expression.
			if s.endsExpression() && !newline {
				return punct('+')
			}
		}
	}
	return punct('-')
}

// brace tells what the `{` just read opens.
func (s *scanner) brace(newline bool) kind {
	top := s.top()
	switch {
	case s.prev.kind == tokClose && s.prev.role.kind == roleParams:
		return kind{kind: kindBlock, scope: s.prev.role.scope, statement: s.prev.role.statement}
	case s.prev.kind == tokArrow:
		last := len(top.arrows) - 1
		scope := top.arrows[last].scope
		top.arrows = top.arrows[:last]
		return kind{kind: kindBlock, scope: scope, statement: true}
	}
	class := s.class
	s.class = noScope
	if n := len(top.classes); n > 0 && (class != noScope || s.endsExpression()) {
		open := top.classes[n-1]
		top.classes = top.classes[:n-1]
		return kind{kind: kindClass, scope: open.scope, statement: open.statement}
	}
	block := false
	switch s.prev.kind {
	case tokStart, tokClause, tokControl, tokLabel, tokBrace, tokClose:
		block = true
	case tokPunct:
		block = s.prev.punct == '{' || s.prev.punct == ';'
	case tokWord, tokValue:
		block = newline
	}
	if block {
		return kind{kind: kindBlock, scope: noScope, statement: true}
	}
	return kind{kind: kindObject}
}

// close ends the innermost level.
func (s *scanner) close(c byte) tok {
	s.endArrows(0)
	k := s.top().kind
	closer := byte('}')
	switch k.kind {
	case kindParen:
		closer = ')'
	case kindBracket:
		closer = ']'
	}
	if len(s.levels) == 1 || c != closer {
		s.refused = true
		return tok{kind: tokBrace, statement: true}
	}
	end := uint32(s.at)
	s.levels = s.levels[:len(s.levels)-1]
	switch k.kind {
	case kindParen:
		s.params = k.begin
		return tok{kind: tokClose, role: k.role}
	case kindBracket:
		return punct(']')
	case kindObject:
		return tok{kind: tokBrace}
	case kindTemplate:
		if s.template() {
			return tok{kind: tokValue}
		}
		s.levels = append(s.levels, newLevel(kind{kind: kindTemplate}))
		return punct('(')
	case kindClass:
		s.finish(k.scope, end)
		return tok{kind: tokBrace, statement: k.statement}
	}
	if k.scope != noScope {
		s.finish(k.scope, end)
	}
	// A member's body leaves its class or object at the next member's name. That of a function in the
	// value of a field does not: a call of it may follow.
	if top := s.top(); top.kind.kind == kindClass && !top.value {
		top.key = len(top.arrows) == 0 && top.key || k.scope == noScope || !k.statement
	}
	return tok{kind: tokBrace, statement: k.statement}
}
