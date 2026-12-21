use crate::query::params::{quote, unicode};

// The functions a Go template of line_format or label_format may call: text/template's own
// and the ones the Go server registers.
const FUNCTIONS: [&str; 91] = [
    "and",
    "call",
    "html",
    "index",
    "slice",
    "js",
    "len",
    "not",
    "or",
    "print",
    "printf",
    "println",
    "urlquery",
    "eq",
    "ge",
    "gt",
    "le",
    "lt",
    "ne",
    "__line__",
    "__timestamp__",
    "ToLower",
    "ToUpper",
    "Replace",
    "Trim",
    "TrimLeft",
    "TrimRight",
    "TrimPrefix",
    "TrimSuffix",
    "TrimSpace",
    "lower",
    "upper",
    "title",
    "trim",
    "trimAll",
    "trimPrefix",
    "trimSuffix",
    "replace",
    "contains",
    "hasPrefix",
    "hasSuffix",
    "repeat",
    "trunc",
    "substr",
    "indent",
    "nindent",
    "alignLeft",
    "alignRight",
    "default",
    "count",
    "regexReplaceAll",
    "regexReplaceAllLiteral",
    "urlencode",
    "urldecode",
    "b64enc",
    "b64dec",
    "int",
    "float64",
    "add",
    "sub",
    "mul",
    "div",
    "mod",
    "addf",
    "subf",
    "mulf",
    "divf",
    "max",
    "min",
    "maxf",
    "minf",
    "ceil",
    "floor",
    "round",
    "now",
    "unixEpoch",
    "unixEpochMillis",
    "unixEpochNanos",
    "date",
    "toDate",
    "toDateInZone",
    "unixToTime",
    "break",
    "continue",
    "block",
    "define",
    "else",
    "end",
    "if",
    "nil",
    "with",
];

#[derive(PartialEq)]
enum Item {
    Eof,
    Error(String),
    Identifier,
    Loop,
    Left,
    Right,
    Other,
}

enum State {
    Text,
    Left,
    Comment,
    Right,
    Action,
    Space,
    Identifier,
    Field(bool),
    Char,
    Number,
    Quote,
    Raw,
}

// text/template's lexer (parse/lex.go), kept for the errors it raises and their lines.
struct Lexer<'a> {
    input: &'a str,
    pos: usize,
    start: usize,
    line: usize,
    start_line: usize,
    depth: i32,
    inside: bool,
    ended: bool,
}

fn space(c: Option<char>) -> bool {
    matches!(c, Some(' ' | '\t' | '\r' | '\n'))
}

fn alphanumeric(c: Option<char>) -> bool {
    c.is_some_and(|c| c == '_' || c.is_alphabetic() || c.is_numeric())
}

fn left_trim(s: &str) -> bool {
    let s = s.as_bytes();
    s.len() >= 2 && s[0] == b'-' && space(Some(s[1] as char))
}

fn right_trim(s: &str) -> bool {
    let s = s.as_bytes();
    s.len() >= 2 && space(Some(s[0] as char)) && s[1] == b'-'
}

const SPACES: [char; 4] = [' ', '\t', '\r', '\n'];

impl<'a> Lexer<'a> {
    fn rest(&self) -> &'a str {
        &self.input[self.pos..]
    }

    fn next(&mut self) -> Option<char> {
        let Some(c) = self.rest().chars().next() else {
            self.ended = true;
            return None;
        };
        self.pos += c.len_utf8();
        if c == '\n' {
            self.line += 1
        }
        Some(c)
    }

    fn backup(&mut self) {
        if self.ended || self.pos == 0 {
            return;
        }
        if let Some(c) = self.input[..self.pos].chars().next_back() {
            self.pos -= c.len_utf8();
            if c == '\n' {
                self.line -= 1
            }
        }
    }

    fn peek(&mut self) -> Option<char> {
        let c = self.next();
        self.backup();
        c
    }

    fn newlines(&self) -> usize {
        self.input[self.start..self.pos].matches('\n').count()
    }

    fn emit(&mut self, item: Item) -> (Item, &'a str, usize) {
        let out = (item, &self.input[self.start..self.pos], self.start_line);
        self.start = self.pos;
        self.start_line = self.line;
        out
    }

    fn ignore(&mut self) {
        self.line += self.newlines();
        self.start = self.pos;
        self.start_line = self.line;
    }

    fn fail(&mut self, message: String) -> (Item, &'a str, usize) {
        (Item::Error(message), "", self.start_line)
    }

    fn at_right(&self) -> (bool, bool) {
        let rest = self.rest();
        if right_trim(rest) && rest[2..].starts_with("}}") {
            return (true, true);
        }
        (rest.starts_with("}}"), false)
    }

    fn at_terminator(&mut self) -> bool {
        let c = self.peek();
        space(c)
            || matches!(c, None | Some('.' | ',' | '|' | ':' | ')' | '('))
            || self.rest().starts_with("}}")
    }

    fn accept(&mut self, valid: &str) -> bool {
        if self.next().is_some_and(|c| valid.contains(c)) {
            return true;
        }
        self.backup();
        false
    }

    fn accept_run(&mut self, valid: &str) {
        while self.next().is_some_and(|c| valid.contains(c)) {}
        self.backup()
    }

    fn scan_number(&mut self) -> bool {
        self.accept("+-");
        let mut digits = "0123456789_";
        if self.accept("0") {
            if self.accept("xX") {
                digits = "0123456789abcdefABCDEF_"
            } else if self.accept("oO") {
                digits = "01234567_"
            } else if self.accept("bB") {
                digits = "01_"
            }
        }
        self.accept_run(digits);
        if self.accept(".") {
            self.accept_run(digits)
        }
        if digits.len() == 11 && self.accept("eE") {
            self.accept("+-");
            self.accept_run("0123456789_")
        }
        if digits.len() == 23 && self.accept("pP") {
            self.accept("+-");
            self.accept_run("0123456789_")
        }
        self.accept("i");
        if alphanumeric(self.peek()) {
            self.next();
            return false;
        }
        true
    }

    fn item(&mut self) -> (Item, &'a str, usize) {
        let mut state = if self.inside {
            State::Action
        } else {
            State::Text
        };
        loop {
            state = match state {
                State::Text => {
                    let Some(x) = self.rest().find("{{") else {
                        self.pos = self.input.len();
                        if self.pos > self.start {
                            self.line += self.newlines();
                            return self.emit(Item::Other);
                        }
                        return self.emit(Item::Eof);
                    };
                    if x > 0 {
                        self.pos += x;
                        let text = &self.input[self.start..self.pos];
                        let trim = if left_trim(&self.rest()[2..]) {
                            text.len() - text.trim_end_matches(SPACES).len()
                        } else {
                            0
                        };
                        self.pos -= trim;
                        self.line += self.newlines();
                        let item = self.emit(Item::Other);
                        self.pos += trim;
                        self.ignore();
                        if !item.1.is_empty() {
                            return item;
                        }
                    }
                    State::Left
                }
                State::Left => {
                    self.pos += 2;
                    let after = if left_trim(self.rest()) { 2 } else { 0 };
                    if self.rest()[after..].starts_with("/*") {
                        self.pos += after;
                        self.ignore();
                        State::Comment
                    } else {
                        let item = self.emit(Item::Left);
                        self.inside = true;
                        self.pos += after;
                        self.ignore();
                        self.depth = 0;
                        return item;
                    }
                }
                State::Comment => {
                    self.pos += 2;
                    let Some(x) = self.rest().find("*/") else {
                        return self.fail("unclosed comment".into());
                    };
                    self.pos += x + 2;
                    let (delimiter, trim) = self.at_right();
                    if !delimiter {
                        return self.fail("comment ends before closing delimiter".into());
                    }
                    self.line += self.newlines();
                    self.emit(Item::Other);
                    self.pos += if trim { 4 } else { 2 };
                    if trim {
                        let rest = self.rest();
                        self.pos += rest.len() - rest.trim_start_matches(SPACES).len();
                    }
                    self.ignore();
                    State::Text
                }
                State::Right => {
                    let trim = self.at_right().1;
                    if trim {
                        self.pos += 2;
                        self.ignore();
                    }
                    self.pos += 2;
                    let item = self.emit(Item::Right);
                    if trim {
                        let rest = self.rest();
                        self.pos += rest.len() - rest.trim_start_matches(SPACES).len();
                        self.ignore();
                    }
                    self.inside = false;
                    return item;
                }
                State::Action => {
                    if self.at_right().0 {
                        if self.depth == 0 {
                            State::Right
                        } else {
                            return self.fail("unclosed left paren".into());
                        }
                    } else {
                        match self.next() {
                            None => return self.fail("unclosed action".into()),
                            c if space(c) => {
                                self.backup();
                                State::Space
                            }
                            Some('=' | '|') => return self.emit(Item::Other),
                            Some(':') => {
                                if self.next() != Some('=') {
                                    return self.fail("expected :=".into());
                                }
                                return self.emit(Item::Other);
                            }
                            Some('"') => State::Quote,
                            Some('`') => State::Raw,
                            Some('$') => {
                                if self.at_terminator() {
                                    return self.emit(Item::Other);
                                }
                                State::Field(true)
                            }
                            Some('\'') => State::Char,
                            Some('.')
                                if self
                                    .rest()
                                    .bytes()
                                    .next()
                                    .is_some_and(|b| !b.is_ascii_digit()) =>
                            {
                                State::Field(false)
                            }
                            Some('.' | '+' | '-' | '0'..='9') => {
                                self.backup();
                                State::Number
                            }
                            c if alphanumeric(c) => {
                                self.backup();
                                State::Identifier
                            }
                            Some('(') => {
                                self.depth += 1;
                                return self.emit(Item::Other);
                            }
                            Some(')') => {
                                self.depth -= 1;
                                if self.depth < 0 {
                                    return self.fail("unexpected right paren".into());
                                }
                                return self.emit(Item::Other);
                            }
                            Some(' '..='~') => return self.emit(Item::Other),
                            Some(c) => {
                                return self.fail(format!(
                                    "unrecognized character in action: {}",
                                    unicode(c)
                                ));
                            }
                        }
                    }
                }
                State::Space => {
                    let mut spaces = 0;
                    while space(self.peek()) {
                        self.next();
                        spaces += 1;
                    }
                    let last = &self.input[self.pos - 1..];
                    if right_trim(last) && last[2..].starts_with("}}") {
                        self.backup();
                        if spaces == 1 {
                            state = State::Right;
                            continue;
                        }
                    }
                    return self.emit(Item::Other);
                }
                State::Identifier => {
                    let mut c = self.next();
                    while alphanumeric(c) {
                        c = self.next()
                    }
                    self.backup();
                    if !self.at_terminator() {
                        return self.fail(format!("bad character {}", unicode(c.unwrap_or(' '))));
                    }
                    return match &self.input[self.start..self.pos] {
                        "range" | "template" => self.emit(Item::Loop),
                        "true" | "false" => self.emit(Item::Other),
                        _ => self.emit(Item::Identifier),
                    };
                }
                State::Field(variable) => {
                    if self.at_terminator() {
                        return self.emit(Item::Other);
                    }
                    let mut c = self.next();
                    while alphanumeric(c) {
                        c = self.next()
                    }
                    self.backup();
                    if !self.at_terminator() {
                        return self.fail(format!("bad character {}", unicode(c.unwrap_or(' '))));
                    }
                    let _ = variable;
                    return self.emit(Item::Other);
                }
                State::Char | State::Quote => {
                    let (end, message) = match state {
                        State::Char => ('\'', "unterminated character constant"),
                        _ => ('"', "unterminated quoted string"),
                    };
                    loop {
                        match self.next() {
                            Some('\\') if !matches!(self.next(), None | Some('\n')) => {}
                            None | Some('\n' | '\\') => return self.fail(message.into()),
                            Some(c) if c == end => break,
                            _ => {}
                        }
                    }
                    return self.emit(Item::Other);
                }
                State::Number => {
                    if !self.scan_number() {
                        let text = &self.input[self.start..self.pos];
                        return self.fail(format!("bad number syntax: {}", quote(text.as_bytes())));
                    }
                    if matches!(self.peek(), Some('+' | '-'))
                        && (!self.scan_number() || !self.input[..self.pos].ends_with('i'))
                    {
                        let text = &self.input[self.start..self.pos];
                        return self.fail(format!("bad number syntax: {}", quote(text.as_bytes())));
                    }
                    return self.emit(Item::Other);
                }
                State::Raw => {
                    loop {
                        match self.next() {
                            None => return self.fail("unterminated raw quoted string".into()),
                            Some('`') => break,
                            _ => {}
                        }
                    }
                    return self.emit(Item::Other);
                }
            }
        }
    }
}

// What Go's template parser answers for a text it cannot lex, a function it does not know,
// or the range and template actions the Go server refuses.
pub(super) fn check(text: &str) -> std::result::Result<(), String> {
    let mut lexer = Lexer {
        input: text,
        pos: 0,
        start: 0,
        line: 1,
        start_line: 1,
        depth: 0,
        inside: false,
        ended: false,
    };
    let (mut action, mut loops) = (0, false);
    loop {
        let (item, value, line) = lexer.item();
        match item {
            Item::Eof => break,
            Item::Left => action = line,
            Item::Right => action = 0,
            Item::Loop => loops = true,
            Item::Identifier if !FUNCTIONS.contains(&value) => {
                return Err(format!(
                    "template: :{line}: function {} not defined",
                    quote(value.as_bytes())
                ));
            }
            Item::Error(message) => {
                let started = if action == 0 || action == line {
                    String::new()
                } else if message.ends_with(" action") {
                    format!(" started at :{action}")
                } else {
                    format!(" in action started at :{action}")
                };
                return Err(format!("template: :{line}: {message}{started}"));
            }
            _ => {}
        }
    }
    if loops {
        return Err("range and template calls are not supported".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::check;

    #[test]
    fn go_template_errors() {
        for (text, want) in [
            ("{{", "template: :1: unclosed action"),
            ("a\n{{ .x\n", "template: :3: unclosed action started at :2"),
            (
                "{{ nope .x }}",
                "template: :1: function \"nope\" not defined",
            ),
            ("{{ (.x }}", "template: :1: unclosed left paren"),
            ("{{ .x) }}", "template: :1: unexpected right paren"),
            ("{{/* a", "template: :1: unclosed comment"),
            ("{{ \"a }}", "template: :1: unterminated quoted string"),
            ("{{ 1x }}", "template: :1: bad number syntax: \"1x\""),
            (
                "{{ range .x }}{{ end }}",
                "range and template calls are not supported",
            ),
        ] {
            assert_eq!(check(text), Err(want.to_string()), "{text}");
        }
        for text in [
            "",
            "plain",
            "{{ .x | ToUpper }} {{- if eq .a \"b\" -}} c {{ end }}",
        ] {
            assert_eq!(check(text), Ok(()), "{text}");
        }
    }
}
