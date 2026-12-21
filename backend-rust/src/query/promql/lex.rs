use crate::query::params::{quote, quote_char, unicode};

pub const EQL: i32 = 57346;
pub const COLON: i32 = 57348;
pub const COMMA: i32 = 57349;
pub const COMMENT: i32 = 57350;
pub const DURATION: i32 = 57351;
pub const EOF: i32 = 57352;
pub const ERROR: i32 = 57353;
pub const IDENTIFIER: i32 = 57354;
pub const LEFT_BRACE: i32 = 57355;
pub const LEFT_BRACKET: i32 = 57356;
pub const LEFT_PAREN: i32 = 57357;
pub const METRIC_IDENTIFIER: i32 = 57360;
pub const NUMBER: i32 = 57361;
pub const RIGHT_BRACE: i32 = 57362;
pub const RIGHT_BRACKET: i32 = 57363;
pub const RIGHT_PAREN: i32 = 57364;
pub const STRING: i32 = 57367;
const OPERATORS_START: i32 = 57382;
pub const ADD: i32 = 57383;
pub const DIV: i32 = 57384;
pub const EQLC: i32 = 57385;
pub const EQL_REGEX: i32 = 57386;
pub const GTE: i32 = 57387;
pub const GTR: i32 = 57388;
pub const TRIM_UPPER: i32 = 57389;
pub const TRIM_LOWER: i32 = 57390;
pub const LAND: i32 = 57391;
pub const LOR: i32 = 57392;
pub const LSS: i32 = 57393;
pub const LTE: i32 = 57394;
pub const LUNLESS: i32 = 57395;
pub const MOD: i32 = 57396;
pub const MUL: i32 = 57397;
pub const NEQ: i32 = 57398;
pub const NEQ_REGEX: i32 = 57399;
pub const POW: i32 = 57400;
pub const SUB: i32 = 57401;
pub const AT: i32 = 57402;
pub const ATAN2: i32 = 57403;
const OPERATORS_END: i32 = 57404;
const AGGREGATORS_START: i32 = 57405;
pub const AVG: i32 = 57406;
pub const BOTTOMK: i32 = 57407;
pub const COUNT: i32 = 57408;
pub const COUNT_VALUES: i32 = 57409;
pub const GROUP: i32 = 57410;
pub const MAX: i32 = 57411;
pub const MIN: i32 = 57412;
pub const QUANTILE: i32 = 57413;
pub const STDDEV: i32 = 57414;
pub const STDVAR: i32 = 57415;
pub const SUM: i32 = 57416;
pub const TOPK: i32 = 57417;
pub const LIMITK: i32 = 57418;
pub const LIMIT_RATIO: i32 = 57419;
const AGGREGATORS_END: i32 = 57420;
const KEYWORDS_START: i32 = 57421;
pub const BOOL: i32 = 57422;
pub const BY: i32 = 57423;
pub const GROUP_LEFT: i32 = 57424;
pub const GROUP_RIGHT: i32 = 57425;
pub const FILL: i32 = 57426;
pub const FILL_LEFT: i32 = 57427;
pub const FILL_RIGHT: i32 = 57428;
pub const IGNORING: i32 = 57429;
pub const OFFSET: i32 = 57430;
pub const SMOOTHED: i32 = 57431;
pub const ANCHORED: i32 = 57432;
pub const ON: i32 = 57433;
pub const WITHOUT: i32 = 57434;
const KEYWORDS_END: i32 = 57435;
pub const START: i32 = 57437;
pub const END: i32 = 57438;
pub const STEP: i32 = 57439;
pub const RANGE: i32 = 57440;
pub const MAX_OF: i32 = 57441;
pub const MIN_OF: i32 = 57442;
pub const START_EXPRESSION: i32 = 57453;
pub const START_METRIC_SELECTOR: i32 = 57454;

const KEYWORDS: &[(&str, i32)] = &[
    ("and", LAND),
    ("or", LOR),
    ("unless", LUNLESS),
    ("atan2", ATAN2),
    ("sum", SUM),
    ("avg", AVG),
    ("count", COUNT),
    ("min", MIN),
    ("max", MAX),
    ("group", GROUP),
    ("stddev", STDDEV),
    ("stdvar", STDVAR),
    ("topk", TOPK),
    ("bottomk", BOTTOMK),
    ("count_values", COUNT_VALUES),
    ("quantile", QUANTILE),
    ("limitk", LIMITK),
    ("limit_ratio", LIMIT_RATIO),
    ("offset", OFFSET),
    ("smoothed", SMOOTHED),
    ("anchored", ANCHORED),
    ("by", BY),
    ("without", WITHOUT),
    ("on", ON),
    ("ignoring", IGNORING),
    ("group_left", GROUP_LEFT),
    ("group_right", GROUP_RIGHT),
    ("fill", FILL),
    ("fill_left", FILL_LEFT),
    ("fill_right", FILL_RIGHT),
    ("bool", BOOL),
    ("start", START),
    ("end", END),
    ("step", STEP),
    ("range", RANGE),
    ("max_of", MAX_OF),
    ("min_of", MIN_OF),
];

const SYMBOLS: &[(i32, &str)] = &[
    (57358, "{{"),
    (57359, "}}"),
    (LEFT_PAREN, "("),
    (RIGHT_PAREN, ")"),
    (LEFT_BRACE, "{"),
    (RIGHT_BRACE, "}"),
    (LEFT_BRACKET, "["),
    (RIGHT_BRACKET, "]"),
    (COMMA, ","),
    (EQL, "="),
    (COLON, ":"),
    (57365, ";"),
    (57347, "_"),
    (57368, "x"),
    (57366, "<space>"),
    (SUB, "-"),
    (ADD, "+"),
    (MUL, "*"),
    (MOD, "%"),
    (DIV, "/"),
    (EQLC, "=="),
    (NEQ, "!="),
    (LTE, "<="),
    (LSS, "<"),
    (GTE, ">="),
    (GTR, ">"),
    (TRIM_UPPER, "</"),
    (TRIM_LOWER, ">/"),
    (EQL_REGEX, "=~"),
    (NEQ_REGEX, "!~"),
    (POW, "^"),
    (AT, "@"),
];

fn keyword(word: &str) -> Option<i32> {
    if !word.is_ascii() {
        return None;
    }
    let lower = word.to_ascii_lowercase();
    match lower.as_str() {
        "inf" | "nan" => Some(NUMBER),
        w => KEYWORDS.iter().find(|(k, _)| *k == w).map(|(_, t)| *t),
    }
}

// Go's ItemTypeStr.
pub fn type_str(t: i32) -> Option<&'static str> {
    SYMBOLS
        .iter()
        .find(|(s, _)| *s == t)
        .map(|(_, s)| *s)
        .or_else(|| KEYWORDS.iter().find(|(_, k)| *k == t).map(|(s, _)| *s))
}

pub fn is_operator(t: i32) -> bool {
    t > OPERATORS_START && t < OPERATORS_END
}

pub fn is_aggregator(t: i32) -> bool {
    t > AGGREGATORS_START && t < AGGREGATORS_END
}

fn is_keyword(t: i32) -> bool {
    t > KEYWORDS_START && t < KEYWORDS_END
}

#[derive(Clone, Debug, Default)]
pub struct Item {
    pub typ: i32,
    pub pos: i64,
    pub val: String,
}

impl Item {
    pub fn end(&self) -> i64 {
        self.pos + self.val.len() as i64
    }

    fn string(&self) -> String {
        match self.typ {
            EOF => "EOF".into(),
            ERROR => self.val.clone(),
            IDENTIFIER | METRIC_IDENTIFIER => quote(self.val.as_bytes()),
            t if is_keyword(t) => format!("<{}>", self.val),
            t if is_operator(t) => format!("<op:{}>", self.val),
            t if is_aggregator(t) => format!("<aggr:{}>", self.val),
            _ if self.val.len() > 10 => {
                let head: String = self.val.chars().take(10).collect();
                format!("{}...", quote(head.as_bytes()))
            }
            _ => quote(self.val.as_bytes()),
        }
    }

    pub fn desc(&self) -> String {
        if type_str(self.typ).is_some() {
            return self.string();
        }
        let kind = match self.typ {
            EOF => return "end of input".into(),
            ERROR => "error".to_string(),
            COMMENT => "comment".into(),
            IDENTIFIER => "identifier".into(),
            METRIC_IDENTIFIER => "metric identifier".into(),
            STRING => "string".into(),
            NUMBER => "number".into(),
            DURATION => "duration".into(),
            t => quote(format!("<Item {t}>").as_bytes()),
        };
        format!("{kind} {}", self.string())
    }
}

#[derive(Clone, Copy)]
enum State {
    Statements,
    InsideBraces,
    LineComment,
    Space,
    Str,
    RawStr,
    Escape,
    NumberOrDuration,
    KeywordOrIdentifier,
    Identifier,
    DurationExpr,
}

pub struct Lexer<'a> {
    pub input: &'a str,
    state: Option<State>,
    pos: usize,
    pub start: usize,
    width: usize,
    pub last_pos: i64,
    paren_depth: i32,
    brace_open: bool,
    bracket_open: bool,
    got_colon: bool,
    got_duration: bool,
    string_open: char,
    item: Option<Item>,
}

fn is_space(c: Option<char>) -> bool {
    matches!(c, Some(' ' | '\t' | '\n' | '\r'))
}

fn is_digit(c: Option<char>) -> bool {
    c.is_some_and(|c| c.is_ascii_digit())
}

fn is_alpha(c: Option<char>) -> bool {
    c.is_some_and(|c| c == '_' || c.is_ascii_alphabetic())
}

fn is_alphanumeric(c: Option<char>) -> bool {
    is_alpha(c) || is_digit(c)
}

fn rune(c: Option<char>) -> String {
    quote_char(c.unwrap_or('\u{FFFD}'))
}

fn duration_keyword(word: &str) -> Option<i32> {
    match word.to_lowercase().as_str() {
        "step" => Some(STEP),
        "range" => Some(RANGE),
        "max_of" => Some(MAX_OF),
        "min_of" => Some(MIN_OF),
        _ => None,
    }
}

impl<'a> Lexer<'a> {
    pub fn new(input: &'a str) -> Self {
        Lexer {
            input,
            state: Some(State::Statements),
            pos: 0,
            start: 0,
            width: 0,
            last_pos: 0,
            paren_depth: 0,
            brace_open: false,
            bracket_open: false,
            got_colon: false,
            got_duration: false,
            string_open: '"',
            item: None,
        }
    }

    pub fn next_item(&mut self) -> Item {
        self.item = None;
        while self.item.is_none() {
            match self.state {
                Some(state) => self.state = self.step(state),
                None => self.emit(EOF),
            }
        }
        let item = self.item.take().unwrap_or_default();
        self.last_pos = item.pos;
        item
    }

    fn next(&mut self) -> Option<char> {
        match self.input[self.pos..].chars().next() {
            Some(c) => {
                self.width = c.len_utf8();
                self.pos += self.width;
                Some(c)
            }
            None => {
                self.width = 0;
                None
            }
        }
    }

    fn peek(&mut self) -> Option<char> {
        let c = self.next();
        self.backup();
        c
    }

    fn backup(&mut self) {
        self.pos -= self.width
    }

    fn emit(&mut self, typ: i32) {
        self.item = Some(Item {
            typ,
            pos: self.start as i64,
            val: self.input[self.start..self.pos].to_string(),
        });
        self.start = self.pos
    }

    fn ignore(&mut self) {
        self.start = self.pos
    }

    fn accept(&mut self, valid: &str) -> bool {
        if self.next().is_some_and(|c| valid.contains(c)) {
            return true;
        }
        self.backup();
        false
    }

    fn is(&mut self, valid: &str) -> bool {
        self.peek().is_some_and(|c| valid.contains(c))
    }

    fn accept_run(&mut self, valid: &str) {
        while self.next().is_some_and(|c| valid.contains(c)) {}
        self.backup()
    }

    fn error(&mut self, message: String) -> Option<State> {
        self.item = Some(Item {
            typ: ERROR,
            pos: self.start as i64,
            val: message,
        });
        None
    }

    fn skip_spaces(&mut self) {
        while is_space(self.peek()) {
            self.next();
        }
        self.ignore()
    }

    fn step(&mut self, state: State) -> Option<State> {
        match state {
            State::Statements => self.statements(),
            State::InsideBraces => self.inside_braces(),
            State::LineComment => {
                self.pos += 1;
                let mut r = self.next();
                while r.is_some_and(|c| c != '\r' && c != '\n') {
                    r = self.next()
                }
                self.backup();
                self.emit(COMMENT);
                Some(State::Statements)
            }
            State::Space => {
                while is_space(self.peek()) {
                    self.next();
                }
                self.ignore();
                Some(State::Statements)
            }
            State::Str => self.string(),
            State::RawStr => loop {
                match self.next() {
                    Some('\u{FFFD}') => return self.error("invalid UTF-8 rune".into()),
                    None => return self.error("unterminated raw string".into()),
                    Some(c) if c == self.string_open => {
                        self.emit(STRING);
                        return Some(State::Statements);
                    }
                    _ => {}
                }
            },
            State::Escape => self.escape(),
            State::NumberOrDuration => {
                if self.scan_number() {
                    self.emit(NUMBER);
                    return Some(State::Statements);
                }
                if self.accept_remaining_duration() {
                    self.backup();
                    self.emit(DURATION);
                    return Some(State::Statements);
                }
                let text = quote(self.input[self.start..self.pos].as_bytes());
                self.error(format!("bad number or duration syntax: {text}"))
            }
            State::KeywordOrIdentifier => {
                while is_alphanumeric(self.peek()) || self.peek() == Some(':') {
                    self.next();
                }
                let word = &self.input[self.start..self.pos];
                match keyword(word) {
                    Some(FILL | FILL_LEFT | FILL_RIGHT) if !self.followed_by_left_paren() => {
                        self.emit(IDENTIFIER)
                    }
                    Some(t) => self.emit(t),
                    None if word.contains(':') => self.emit(METRIC_IDENTIFIER),
                    None => self.emit(IDENTIFIER),
                }
                Some(State::Statements)
            }
            State::Identifier => {
                while is_alphanumeric(self.peek()) {
                    self.next();
                }
                self.emit(IDENTIFIER);
                Some(State::Statements)
            }
            State::DurationExpr => self.duration_expr(),
        }
    }

    fn followed_by_left_paren(&self) -> bool {
        self.input[self.pos..]
            .chars()
            .find(|c| !is_space(Some(*c)))
            == Some('(')
    }

    fn scan_duration_keyword(&mut self) -> bool {
        while is_alpha(self.peek()) {
            self.next();
        }
        match duration_keyword(&self.input[self.start..self.pos]) {
            Some(t) => {
                self.emit(t);
                true
            }
            None => false,
        }
    }

    fn statements(&mut self) -> Option<State> {
        if self.brace_open {
            return Some(State::InsideBraces);
        }
        if self.input[self.pos..].starts_with('#') {
            return Some(State::LineComment);
        }
        let r = self.next();
        match r {
            None => {
                if self.paren_depth != 0 {
                    return self.error("unclosed left parenthesis".into());
                }
                if self.bracket_open {
                    return self.error("unclosed left bracket".into());
                }
                self.emit(EOF);
                return None;
            }
            Some(',') => self.emit(COMMA),
            c if is_space(c) => return Some(State::Space),
            Some('*') => self.emit(MUL),
            Some('/') => self.emit(DIV),
            Some('%') => self.emit(MOD),
            Some('+') => self.emit(ADD),
            Some('-') => self.emit(SUB),
            Some('^') => self.emit(POW),
            Some('=') => match self.peek() {
                Some('=') => {
                    self.next();
                    self.emit(EQLC)
                }
                Some('~') => return self.error("unexpected character after '=': '~'".into()),
                _ => self.emit(EQL),
            },
            Some('!') => {
                let t = self.next();
                if t != Some('=') {
                    return self.error(format!("unexpected character after '!': {}", rune(t)));
                }
                self.emit(NEQ)
            }
            Some('<') => match self.peek() {
                Some('=') => {
                    self.next();
                    self.emit(LTE)
                }
                Some('/') => {
                    self.next();
                    self.emit(TRIM_UPPER)
                }
                _ => self.emit(LSS),
            },
            Some('>') => match self.peek() {
                Some('=') => {
                    self.next();
                    self.emit(GTE)
                }
                Some('/') => {
                    self.next();
                    self.emit(TRIM_LOWER)
                }
                _ => self.emit(GTR),
            },
            c if is_digit(c) || (c == Some('.') && is_digit(self.peek())) => {
                self.backup();
                return Some(State::NumberOrDuration);
            }
            Some(c @ ('"' | '\'')) => {
                self.string_open = c;
                return Some(State::Str);
            }
            Some('`') => {
                self.string_open = '`';
                return Some(State::RawStr);
            }
            c if is_alpha(c) || c == Some(':') => {
                if !self.bracket_open {
                    self.backup();
                    return Some(State::KeywordOrIdentifier);
                }
                if c == Some(':') {
                    if self.got_colon {
                        return self.error("unexpected colon ':'".into());
                    }
                    self.emit(COLON);
                    self.got_colon = true;
                    return Some(State::Statements);
                }
                if matches!(c, Some('s' | 'S' | 'r' | 'R' | 'm' | 'M')) && self.scan_duration_keyword()
                {
                    return Some(State::Statements);
                }
                return self.error(format!("unexpected character: {}, expected ':'", rune(c)));
            }
            Some('(') => {
                self.emit(LEFT_PAREN);
                self.paren_depth += 1;
                return Some(State::Statements);
            }
            Some(')') => {
                self.emit(RIGHT_PAREN);
                self.paren_depth -= 1;
                if self.paren_depth < 0 {
                    return self.error("unexpected right parenthesis ')'".into());
                }
                return Some(State::Statements);
            }
            Some('{') => {
                self.emit(LEFT_BRACE);
                self.brace_open = true;
                return Some(State::InsideBraces);
            }
            Some('[') => {
                if self.bracket_open {
                    return self.error("unexpected left bracket '['".into());
                }
                self.got_colon = false;
                self.got_duration = false;
                self.emit(LEFT_BRACKET);
                if is_space(self.peek()) {
                    self.skip_spaces()
                }
                self.bracket_open = true;
                return Some(State::DurationExpr);
            }
            Some(']') => {
                if !self.bracket_open {
                    return self.error("unexpected right bracket ']'".into());
                }
                self.emit(RIGHT_BRACKET);
                self.bracket_open = false
            }
            Some('@') => self.emit(AT),
            c => return self.error(format!("unexpected character: {}", rune(c))),
        }
        Some(State::Statements)
    }

    fn inside_braces(&mut self) -> Option<State> {
        if self.input[self.pos..].starts_with('#') {
            return Some(State::LineComment);
        }
        let r = self.next();
        match r {
            None => return self.error("unexpected end of input inside braces".into()),
            c if is_space(c) => return Some(State::Space),
            c if is_alpha(c) => {
                self.backup();
                return Some(State::Identifier);
            }
            Some(',') => self.emit(COMMA),
            Some(c @ ('"' | '\'')) => {
                self.string_open = c;
                return Some(State::Str);
            }
            Some('`') => {
                self.string_open = '`';
                return Some(State::RawStr);
            }
            Some('=') => {
                if self.next() == Some('~') {
                    self.emit(EQL_REGEX);
                } else {
                    self.backup();
                    self.emit(EQL);
                }
            }
            Some('!') => match self.next() {
                Some('~') => self.emit(NEQ_REGEX),
                Some('=') => self.emit(NEQ),
                n => {
                    return self.error(format!(
                        "unexpected character after '!' inside braces: {}",
                        rune(n)
                    ))
                }
            },
            Some('{') => return self.error("unexpected left brace '{'".into()),
            Some('}') => {
                self.emit(RIGHT_BRACE);
                self.brace_open = false;
                return Some(State::Statements);
            }
            c => return self.error(format!("unexpected character inside braces: {}", rune(c))),
        }
        Some(State::InsideBraces)
    }

    fn string(&mut self) -> Option<State> {
        loop {
            match self.next() {
                Some('\\') => return Some(State::Escape),
                Some('\u{FFFD}') => return self.error("invalid UTF-8 rune".into()),
                None | Some('\n') => return self.error("unterminated quoted string".into()),
                Some(c) if c == self.string_open => {
                    self.emit(STRING);
                    return Some(State::Statements);
                }
                _ => {}
            }
        }
    }

    fn escape(&mut self) -> Option<State> {
        let mut ch = self.next();
        let (mut n, base, max) = match ch {
            Some('a' | 'b' | 'f' | 'n' | 'r' | 't' | 'v' | '\\') => return Some(State::Str),
            Some(c) if c == self.string_open => return Some(State::Str),
            Some('0'..='7') => (3, 8, 255),
            Some('x') => {
                ch = self.next();
                (2, 16, 255)
            }
            Some('u') => {
                ch = self.next();
                (4, 16, 0x10FFFF)
            }
            Some('U') => {
                ch = self.next();
                (8, 16, 0x10FFFF)
            }
            None => return self.error("escape sequence not terminated".into()),
            Some(c) => return self.error(format!("unknown escape sequence {}", unicode(c))),
        };
        let mut x: u32 = 0;
        while n > 0 {
            let d = ch.and_then(|c| c.to_digit(16)).unwrap_or(16);
            if d >= base {
                return match ch {
                    None => self.error("escape sequence not terminated".into()),
                    Some(c) => self.error(format!(
                        "illegal character {} in escape sequence",
                        unicode(c)
                    )),
                };
            }
            x = x * base + d;
            n -= 1;
            if n > 0 {
                ch = self.next()
            }
        }
        if x > max || (0xD800..0xE000).contains(&x) {
            return self.error("escape sequence is an invalid Unicode code point".into());
        }
        Some(State::Str)
    }

    fn scan_number(&mut self) -> bool {
        let initial = self.pos;
        let mut digits = "0123456789";
        if self.accept("0") && self.accept("xX") {
            self.accept("_");
            digits = "0123456789abcdefABCDEF";
        }
        let all = format!("{digits}._eE");
        self.accept(".");
        self.accept(digits);
        let (mut dot, mut exponent) = (false, false);
        while self.is(&all) {
            if self.is(".") && dot {
                self.accept(".");
                return false;
            }
            if self.is("eE") && exponent {
                self.accept("eE");
                return false;
            }
            if self.accept(".") {
                dot = true;
                if self.accept("_.") || digits.len() > 10 {
                    return false;
                }
                continue;
            }
            if self.accept("eE") {
                exponent = true;
                self.accept("+-");
                if self.accept("._eE") || self.peek().is_none() {
                    return false;
                }
                continue;
            }
            if self.accept("_") {
                if self.accept("._eE") || self.peek().is_none() {
                    return false;
                }
                continue;
            }
            self.accept_run(digits)
        }
        self.pos != initial && !is_alphanumeric(self.peek())
    }

    fn accept_remaining_duration(&mut self) -> bool {
        if !self.accept("smhdwy") {
            return false;
        }
        self.accept("s");
        while self.accept("0123456789") {
            while self.accept("0123456789") {}
            if !self.accept("smhdw") {
                return false;
            }
            self.accept("s");
        }
        !is_alphanumeric(self.next())
    }

    fn duration_expr(&mut self) -> Option<State> {
        let r = self.next();
        match r {
            None => return self.error("unexpected end of input in duration expression".into()),
            Some(']') => {
                self.emit(RIGHT_BRACKET);
                self.bracket_open = false;
                self.got_colon = false;
                return Some(State::Statements);
            }
            Some(':') => {
                self.emit(COLON);
                if !self.got_duration {
                    return self
                        .error("unexpected colon before duration in duration expression".into());
                }
                if self.got_colon {
                    return self.error("unexpected repeated colon in duration expression".into());
                }
                self.got_colon = true;
            }
            Some('(') => {
                self.emit(LEFT_PAREN);
                self.paren_depth += 1;
            }
            Some(')') => {
                self.emit(RIGHT_PAREN);
                self.paren_depth -= 1;
                if self.paren_depth < 0 {
                    return self.error("unexpected right parenthesis ')'".into());
                }
            }
            c if is_space(c) => self.skip_spaces(),
            Some('+') => self.emit(ADD),
            Some('-') => self.emit(SUB),
            Some('*') => self.emit(MUL),
            Some('/') => self.emit(DIV),
            Some('%') => self.emit(MOD),
            Some('^') => self.emit(POW),
            Some(',') => self.emit(COMMA),
            Some('s' | 'S' | 'r' | 'R' | 'm' | 'M') => {
                if !self.scan_duration_keyword() {
                    return self.error(format!(
                        "unexpected character in duration expression: {}",
                        rune(r)
                    ));
                }
                self.got_duration = true;
            }
            c if is_digit(c) || (c == Some('.') && is_digit(self.peek())) => {
                self.backup();
                self.got_duration = true;
                return Some(State::NumberOrDuration);
            }
            c => {
                return self.error(format!(
                    "unexpected character in duration expression: {}",
                    rune(c)
                ))
            }
        }
        Some(State::DurationExpr)
    }

    // Go's findPrevRightParen.
    pub fn prev_right_paren(&self, fallback: i64) -> i64 {
        let bytes = self.input.as_bytes();
        let last = self.last_pos;
        if fallback <= 0
            || fallback > bytes.len() as i64
            || last <= 0
            || last >= bytes.len() as i64
            || bytes[last as usize] != b')'
        {
            return fallback;
        }
        let mut i = last as usize - 1;
        while i > 0 {
            match bytes[i] {
                b')' => return i as i64 + 1,
                b' ' | b'\t' | b'\n' | b'\r' => i -= 1,
                _ => return fallback,
            }
        }
        fallback
    }
}
