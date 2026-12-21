use super::*;
use crate::query::params::{float, model_duration, quote, quote_char};

// The Go server's LogQL grammar (logquery/lex.go, syntax.go, metric.go), kept for what it
// refuses and where: a query passes here before the stages are compiled.

const MAX_QUERY: usize = 16 << 10;

const PUNCTS: [&str; 29] = [
    "|=", "|~", "|>", "!=", "!~", "!>", "=~", "==", ">=", "<=", "{", "}", "(", ")", "[", "]", ",",
    "=", "|", ">", "<", "+", "-", "*", "/", "%", "^", ":", "@",
];
const COMPARISONS: [&str; 9] = ["=", "!=", "=~", "!~", "==", ">", ">=", "<", "<="];
const STAGES: [&str; 11] = [
    "json",
    "logfmt",
    "unpack",
    "regexp",
    "pattern",
    "decolorize",
    "line_format",
    "label_format",
    "drop",
    "keep",
    "unwrap",
];
const RESERVED: [&str; 3] = ["__error__", "__error_details__", "__name__"];

#[derive(Clone, Copy, PartialEq)]
enum Tok {
    Eof,
    Ident,
    Str,
    Number,
    Punct,
}

struct Token {
    kind: Tok,
    text: String,
    pos: usize,
}

impl Token {
    fn is(&self, punct: &str) -> bool {
        self.kind == Tok::Punct && self.text == punct
    }

    fn is_ident(&self, name: &str) -> bool {
        self.kind == Tok::Ident && self.text == name
    }

    fn show(&self) -> String {
        match self.kind {
            Tok::Eof => "end of query".into(),
            _ => quote(self.text.as_bytes()),
        }
    }
}

fn at(pos: usize, message: String) -> Error {
    err(
        400,
        &format!("parse error at position {}: {message}", pos + 1),
    )
}

fn too_long(query: &str) -> Result<()> {
    if query.len() > MAX_QUERY {
        return Err(err(
            400,
            &format!(
                "the query is {} bytes long; a query may be at most {MAX_QUERY}",
                query.len()
            ),
        ));
    }
    Ok(())
}

fn alnum(c: u8) -> bool {
    c.is_ascii_alphanumeric()
}

fn valid_label_name(name: &str) -> bool {
    let bytes = name.as_bytes();
    !bytes.is_empty() && !bytes[0].is_ascii_digit() && bytes.iter().all(|c| alnum(*c) || *c == b'_')
}

// Go's strconv.Unquote of a double-quoted string, without its quotes.
fn unquote(body: &[u8]) -> Option<String> {
    let mut out = Vec::with_capacity(body.len());
    let mut i = 0;
    let hex = |digits: &[u8]| {
        std::str::from_utf8(digits)
            .ok()
            .and_then(|s| u32::from_str_radix(s, 16).ok())
    };
    while i < body.len() {
        let c = body[i];
        i += 1;
        if c != b'\\' {
            if c == b'"' || c == b'\n' {
                return None;
            }
            out.push(c);
            continue;
        }
        let escape = *body.get(i)?;
        i += 1;
        match escape {
            b'a' => out.push(7),
            b'b' => out.push(8),
            b'f' => out.push(12),
            b'n' => out.push(b'\n'),
            b'r' => out.push(b'\r'),
            b't' => out.push(b'\t'),
            b'v' => out.push(11),
            b'\\' | b'"' => out.push(escape),
            b'x' => {
                let digits = body.get(i..i + 2)?;
                if !digits.iter().all(u8::is_ascii_hexdigit) {
                    return None;
                }
                out.push(hex(digits)? as u8);
                i += 2
            }
            b'u' | b'U' => {
                let n = if escape == b'u' { 4 } else { 8 };
                let digits = body.get(i..i + n)?;
                if !digits.iter().all(u8::is_ascii_hexdigit) {
                    return None;
                }
                let c = char::from_u32(hex(digits)?)?;
                out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
                i += n
            }
            b'0'..=b'7' => {
                let digits = body.get(i - 1..i + 2)?;
                if !digits.iter().all(|d| (b'0'..=b'7').contains(d)) {
                    return None;
                }
                let value = digits.iter().fold(0u32, |v, d| v * 8 + u32::from(d - b'0'));
                out.push(u8::try_from(value).ok()?);
                i += 2
            }
            _ => return None,
        }
    }
    Some(String::from_utf8_lossy(&out).into_owned())
}

fn quoted(input: &str, start: usize) -> Result<(usize, String)> {
    let bytes = input.as_bytes();
    let mut i = start + 1;
    while i < bytes.len() {
        match bytes[i] {
            b'\\' => {
                i += 2;
                continue;
            }
            b'"' => {
                return match unquote(&bytes[start + 1..i]) {
                    Some(value) => Ok((i + 1, value)),
                    None => Err(at(
                        start,
                        format!("invalid string {}: invalid syntax", &input[start..=i]),
                    )),
                };
            }
            b'\n' => break,
            _ => i += 1,
        }
    }
    Err(at(start, "unterminated string".into()))
}

fn lex(input: &str) -> Result<Vec<Token>> {
    let bytes = input.as_bytes();
    let mut tokens = vec![];
    let mut i = 0;
    let token = |kind, text: &str, pos| Token {
        kind,
        text: text.to_string(),
        pos,
    };
    while i < bytes.len() {
        let c = bytes[i];
        match c {
            b' ' | b'\t' | b'\n' | b'\r' => i += 1,
            b'#' => {
                while i < bytes.len() && bytes[i] != b'\n' {
                    i += 1
                }
            }
            b'"' => {
                let (end, value) = quoted(input, i)?;
                tokens.push(token(Tok::Str, &value, i));
                i = end
            }
            b'`' => {
                let Some(end) = input[i + 1..].find('`') else {
                    return Err(at(i, "unterminated raw string".into()));
                };
                tokens.push(token(Tok::Str, &input[i + 1..i + 1 + end], i));
                i += end + 2
            }
            _ if c.is_ascii_digit()
                || c == b'.' && bytes.get(i + 1).is_some_and(u8::is_ascii_digit) =>
            {
                let start = i;
                while i < bytes.len() && (alnum(bytes[i]) || bytes[i] == b'.') {
                    if matches!(bytes[i], b'e' | b'E')
                        && matches!(bytes.get(i + 1), Some(b'-' | b'+'))
                        && i > start
                        && bytes[start..i]
                            .iter()
                            .all(|b| b.is_ascii_digit() || *b == b'.')
                    {
                        i += 2;
                        continue;
                    }
                    i += 1
                }
                if input[i..].starts_with("µs") || input[i..].starts_with("μs") {
                    i += "µs".len()
                }
                tokens.push(token(Tok::Number, &input[start..i], start))
            }
            _ if c == b'_' || c.is_ascii_alphabetic() => {
                let start = i;
                while i < bytes.len() && (alnum(bytes[i]) || matches!(bytes[i], b'_' | b':')) {
                    i += 1
                }
                tokens.push(token(Tok::Ident, &input[start..i], start))
            }
            b'$' => {
                let mut end = i + 1;
                while end < bytes.len() && (alnum(bytes[end]) || bytes[end] == b'_') {
                    end += 1
                }
                return Err(at(
                    i,
                    format!(
                        "{} is a variable the client should have replaced",
                        &input[i..end]
                    ),
                ));
            }
            _ => {
                let Some(punct) = PUNCTS.iter().find(|p| input[i..].starts_with(**p)) else {
                    let c = input[i..].chars().next().unwrap_or('\u{fffd}');
                    return Err(at(i, format!("unexpected character {}", quote_char(c))));
                };
                tokens.push(token(Tok::Punct, punct, i));
                i += punct.len()
            }
        }
    }
    tokens.push(token(Tok::Eof, "", input.len()));
    Ok(tokens)
}

// What the regex crate says about a pattern, in the words of Go's regexp/syntax.
pub(crate) fn go_regex_error(pattern: &str, message: &str) -> String {
    let lines: Vec<&str> = message.lines().collect();
    let reason = lines
        .last()
        .map_or(message, |line| line.strip_prefix("error: ").unwrap_or(line));
    let marked = lines
        .iter()
        .find(|line| line.trim_start().starts_with('^') && line.trim().chars().all(|c| c == '^'))
        .and_then(|line| {
            let start = line
                .chars()
                .take_while(|c| *c == ' ')
                .count()
                .checked_sub(4)?;
            let chars: Vec<char> = pattern.chars().collect();
            let end = (start + line.trim().len()).min(chars.len());
            Some((
                chars.get(start..end)?.iter().collect::<String>(),
                chars.get(start..)?.iter().collect::<String>(),
            ))
        });
    let (at, rest) = marked.unwrap_or_default();
    match reason {
        "unclosed group" => format!("missing closing ): `{pattern}`"),
        "unopened group" => format!("unexpected ): `{pattern}`"),
        "unclosed character class" => format!("missing closing ]: `{rest}`"),
        "repetition operator missing expression" => {
            format!("missing argument to repetition operator: `{at}`")
        }
        "incomplete escape sequence, reached end of pattern prematurely" => {
            "trailing backslash at end of expression: ``".into()
        }
        "unrecognized escape sequence" => format!("invalid escape sequence: `{at}`"),
        "invalid character class range, the start must be <= the end" => {
            format!("invalid character class range: `{at}`")
        }
        _ => reason.to_string(),
    }
}

fn regex(value: &Token) -> Result<Regex> {
    Regex::new(&value.text).map_err(|e| {
        at(
            value.pos,
            format!(
                "invalid regular expression {}: error parsing regexp: {}",
                quote(value.text.as_bytes()),
                go_regex_error(&value.text, &e.to_string())
            ),
        )
    })
}

fn pattern(s: &str) -> std::result::Result<usize, String> {
    let bytes = s.as_bytes();
    let (mut parts, mut literal, mut capture, mut names) = (0, false, false, vec![]);
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'<'
            && let Some(end) = s[i..].find('>')
            && end > 1
        {
            let name = &s[i + 1..i + end];
            if name == "_" || valid_label_name(name) {
                if capture && !literal {
                    return Err("two captures must be separated by literal text".into());
                }
                if name != "_" {
                    if names.contains(&name) {
                        return Err(format!("the capture <{name}> appears twice"));
                    }
                    names.push(name)
                }
                (capture, literal) = (true, false);
                parts += 1;
                i += end + 1;
                continue;
            }
        }
        if !literal {
            parts += 1
        }
        literal = true;
        i += 1
    }
    if parts == 0 {
        return Err("the pattern is empty".into());
    }
    Ok(names.len())
}

fn json_path(expr: &str) -> std::result::Result<(), String> {
    let bytes = expr.as_bytes();
    let (mut i, mut parts) = (0, 0);
    while i < bytes.len() {
        match bytes[i] {
            b'.' => i += 1,
            b'[' if bytes.get(i + 1) == Some(&b'"') => {
                let end = quoted(expr, i + 1).map_err(|_| "invalid quoted key")?.0;
                if bytes.get(end) != Some(&b']') {
                    return Err("invalid quoted key".into());
                }
                parts += 1;
                i = end + 1
            }
            b'[' => {
                let Some(end) = expr[i..].find(']') else {
                    return Err("unclosed [".into());
                };
                let inner = &expr[i + 1..i + end];
                let digits = inner.strip_prefix('+').unwrap_or(inner);
                if digits.is_empty()
                    || !digits.bytes().all(|b| b.is_ascii_digit())
                    || digits.parse::<i64>().is_err()
                {
                    return Err(format!("invalid index [{inner}]"));
                }
                parts += 1;
                i += end + 1
            }
            _ => {
                while i < bytes.len() && !matches!(bytes[i], b'.' | b'[') {
                    i += 1
                }
                parts += 1
            }
        }
    }
    if parts == 0 {
        return Err("empty expression".into());
    }
    Ok(())
}

// Whether Go's time.ParseDuration reads s.
fn go_duration_ok(s: &str) -> bool {
    let mut s = s.strip_prefix(['-', '+']).unwrap_or(s);
    if s == "0" {
        return true;
    }
    if s.is_empty() {
        return false;
    }
    let digits = |s: &str| s.len() - s.trim_start_matches(|c: char| c.is_ascii_digit()).len();
    while !s.is_empty() {
        let whole = digits(s);
        s = &s[whole..];
        let mut fraction = 0;
        if let Some(rest) = s.strip_prefix('.') {
            fraction = digits(rest);
            s = &rest[fraction..];
        }
        if whole == 0 && fraction == 0 {
            return false;
        }
        let unit = s.len()
            - s.trim_start_matches(|c: char| c != '.' && !c.is_ascii_digit())
                .len();
        if !matches!(
            &s[..unit],
            "ns" | "us" | "µs" | "μs" | "ms" | "s" | "m" | "h"
        ) {
            return false;
        }
        s = &s[unit..];
    }
    true
}

// Whether humanize.ParseBytes reads s.
fn bytes_ok(s: &str) -> bool {
    let split = s
        .find(|c: char| !(c.is_ascii_digit() || c == '.' || c == ','))
        .unwrap_or(s.len());
    let Some(number) = float(&s[..split].replace(',', "")) else {
        return false;
    };
    let size = match s[split..].trim().to_lowercase().as_str() {
        "" | "b" => 1.0,
        "kib" | "ki" => 1024.0,
        "kb" | "k" => 1e3,
        "mib" | "mi" => 1_048_576.0,
        "mb" | "m" => 1e6,
        "gib" | "gi" => 1_073_741_824.0,
        "gb" | "g" => 1e9,
        "tib" | "ti" => 1_099_511_627_776.0,
        "tb" | "t" => 1e12,
        "pib" | "pi" => 1_125_899_906_842_624.0,
        "pb" | "p" => 1e15,
        "eib" | "ei" => 1_152_921_504_606_846_976.0,
        "eb" | "e" => 1e18,
        _ => return false,
    };
    number * size < u64::MAX as f64
}

#[derive(Default)]
struct Log {
    stages: usize,
    unwrap: bool,
}

struct Parser<'a> {
    tokens: &'a [Token],
    i: usize,
    in_range: bool,
}

impl<'a> Parser<'a> {
    fn peek_at(&self, n: usize) -> &'a Token {
        &self.tokens[(self.i + n).min(self.tokens.len() - 1)]
    }

    fn peek(&self) -> &'a Token {
        self.peek_at(0)
    }

    fn next(&mut self) -> &'a Token {
        let t = self.peek();
        if t.kind != Tok::Eof {
            self.i += 1
        }
        t
    }

    fn expect(&mut self, punct: &str) -> Result<&'a Token> {
        let t = self.next();
        if !t.is(punct) {
            return Err(at(
                t.pos,
                format!("expected {}, found {}", quote(punct.as_bytes()), t.show()),
            ));
        }
        Ok(t)
    }

    fn expect_string(&mut self, what: &str) -> Result<&'a Token> {
        let t = self.next();
        if t.kind != Tok::Str {
            return Err(at(
                t.pos,
                format!("expected a string for {what}, found {}", t.show()),
            ));
        }
        Ok(t)
    }

    fn expect_ident(&mut self, what: &str) -> Result<&'a Token> {
        let t = self.next();
        if t.kind != Tok::Ident {
            return Err(at(t.pos, format!("expected {what}, found {}", t.show())));
        }
        Ok(t)
    }

    fn log_parens(&mut self) -> Result<Log> {
        if !self.peek().is("(") {
            return self.log();
        }
        self.next();
        let log = self.log_parens()?;
        self.expect(")")?;
        Ok(log)
    }

    fn log(&mut self) -> Result<Log> {
        self.selector()?;
        let mut log = Log::default();
        loop {
            let t = self.peek();
            if t.kind != Tok::Punct {
                return Ok(log);
            }
            match t.text.as_str() {
                "|=" | "!=" | "|~" | "!~" | "|>" | "!>" => {
                    self.next();
                    self.line_filter(t)?;
                    if log.unwrap {
                        return Err(at(t.pos, "only label filters may follow unwrap".into()));
                    }
                    log.stages += 1
                }
                "|" => {
                    self.next();
                    self.pipe_stage(&mut log)?
                }
                _ => return Ok(log),
            }
        }
    }

    fn selector(&mut self) -> Result<()> {
        let open = self.expect("{")?;
        let (mut matchers, mut solid) = (0, false);
        while !self.peek().is("}") {
            solid |= !self.matcher()?;
            matchers += 1;
            let t = self.peek();
            if t.is(",") {
                self.next();
                continue;
            }
            if !t.is("}") {
                return Err(at(
                    t.pos,
                    format!(
                        "expected \",\" or \"}}\" in the stream selector, found {}",
                        t.show()
                    ),
                ));
            }
        }
        self.next();
        if matchers == 0 {
            return Err(at(
                open.pos,
                "a stream selector needs at least one label matcher".into(),
            ));
        }
        if !solid {
            return Err(at(
                open.pos,
                "queries require at least one regexp or equality matcher that does not have an empty-compatible value. For instance, app=~\".*\" does not meet this requirement, but app=~\".+\" will".into(),
            ));
        }
        Ok(())
    }

    // Answers whether the matcher lets a stream without the label through.
    fn matcher(&mut self) -> Result<bool> {
        let name = self.next();
        if !matches!(name.kind, Tok::Ident | Tok::Str) {
            return Err(at(
                name.pos,
                format!("expected a label name, found {}", name.show()),
            ));
        }
        let op = self.next();
        self.string_matcher(name, op, &op.text)
    }

    fn string_matcher(&mut self, name: &Token, at_op: &Token, op: &str) -> Result<bool> {
        if at_op.kind != Tok::Punct || !matches!(op, "=" | "!=" | "=~" | "!~") {
            return Err(at(
                at_op.pos,
                format!(
                    "expected =, !=, =~ or !~ after {}, found {}",
                    name.text,
                    at_op.show()
                ),
            ));
        }
        let value = self.expect_string("the label value")?;
        if !op.ends_with('~') {
            return Ok(value.text.is_empty() == (op == "="));
        }
        regex(value)?;
        let anchored = Regex::new(&format!("^(?s:{})$", value.text)).map_err(|e| {
            at(
                value.pos,
                format!(
                    "invalid regular expression {}: error parsing regexp: {}",
                    quote(value.text.as_bytes()),
                    go_regex_error(&value.text, &e.to_string())
                ),
            )
        })?;
        Ok(anchored.is_match("") == (op == "=~"))
    }

    fn line_filter(&mut self, op: &Token) -> Result<()> {
        loop {
            let t = self.peek();
            if t.is_ident("ip") {
                return Err(at(t.pos, "the ip() line filter is not supported".into()));
            }
            let value = self.expect_string("the line filter")?;
            match op.text.as_str() {
                "|~" | "!~" => {
                    regex(value)?;
                }
                "|>" | "!>" => {
                    pattern(&value.text).map_err(|e| {
                        at(
                            value.pos,
                            format!("invalid pattern {}: {e}", quote(value.text.as_bytes())),
                        )
                    })?;
                }
                _ => {}
            }
            if !self.peek().is_ident("or") {
                return Ok(());
            }
            self.next();
        }
    }

    fn starts_label_filter(&self) -> bool {
        let op = self.peek_at(1);
        op.kind == Tok::Punct && COMPARISONS.contains(&op.text.as_str())
    }

    fn pipe_stage(&mut self, log: &mut Log) -> Result<()> {
        let t = self.peek();
        let keyword = t.kind == Tok::Ident
            && STAGES.contains(&t.text.as_str())
            && !self.starts_label_filter();
        if log.unwrap {
            if keyword {
                return Err(at(t.pos, "only label filters may follow unwrap".into()));
            }
            return self.filter_or();
        }
        if !keyword {
            log.stages += 1;
            return self.filter_or();
        }
        self.next();
        match t.text.as_str() {
            "json" => self.extract(true)?,
            "logfmt" => self.extract(false)?,
            "regexp" => {
                let value = self.expect_string("regexp")?;
                let re = regex(value)?;
                let mut named = false;
                for name in re.capture_names().flatten() {
                    if !valid_label_name(name) {
                        return Err(at(
                            value.pos,
                            format!("invalid capture group name {}", quote(name.as_bytes())),
                        ));
                    }
                    named = true
                }
                if !named {
                    return Err(at(
                        value.pos,
                        format!(
                            "the regular expression {} has no named capture group",
                            quote(value.text.as_bytes())
                        ),
                    ));
                }
            }
            "pattern" => {
                let value = self.expect_string("pattern")?;
                let shown = quote(value.text.as_bytes());
                let names = pattern(&value.text)
                    .map_err(|e| at(value.pos, format!("invalid pattern {shown}: {e}")))?;
                if names == 0 {
                    return Err(at(
                        value.pos,
                        format!("the pattern {shown} captures nothing"),
                    ));
                }
            }
            "line_format" => {
                let value = self.expect_string("line_format")?;
                actions::check(&value.text)
                    .map_err(|e| at(value.pos, format!("invalid line_format template: {e}")))?
            }
            "label_format" => self.label_format()?,
            "drop" | "keep" => self.label_items(&t.text)?,
            "unwrap" => {
                if !self.in_range {
                    return Err(at(
                        t.pos,
                        "unwrap can only be used inside a range aggregation such as sum_over_time"
                            .into(),
                    ));
                }
                self.unwrap()?;
                log.unwrap = true;
                return Ok(());
            }
            _ => {}
        }
        log.stages += 1;
        Ok(())
    }

    fn extract(&mut self, json: bool) -> Result<()> {
        while !json
            && self.peek().is("-")
            && self.peek_at(1).is("-")
            && self.peek_at(2).kind == Tok::Ident
        {
            let flag = self.peek_at(2);
            match flag.text.as_str() {
                "strict" => {}
                "keep" => {
                    if !self.peek_at(3).is("-") || !self.peek_at(4).is_ident("empty") {
                        return Err(at(flag.pos, "unknown logfmt flag".into()));
                    }
                    self.i += 2
                }
                other => return Err(at(flag.pos, format!("unknown logfmt flag --{other}"))),
            }
            self.i += 3
        }
        while self.peek().kind == Tok::Ident && !self.starts_label_filter_after_params() {
            let name = self.next();
            if !valid_label_name(&name.text) {
                return Err(at(
                    name.pos,
                    format!("invalid label name {}", quote(name.text.as_bytes())),
                ));
            }
            let mut expr = &name.text;
            if self.peek().is("=") {
                self.next();
                expr = &self.expect_string("the extraction expression")?.text
            }
            if json {
                json_path(expr).map_err(|e| {
                    at(
                        name.pos,
                        format!("invalid JSON expression {}: {e}", quote(expr.as_bytes())),
                    )
                })?
            }
            if !self.peek().is(",") {
                break;
            }
            self.next();
        }
        Ok(())
    }

    fn starts_label_filter_after_params(&self) -> bool {
        let op = self.peek_at(1);
        if op.kind != Tok::Punct {
            return false;
        }
        match op.text.as_str() {
            "=" => self.peek_at(2).kind != Tok::Str,
            other => COMPARISONS.contains(&other),
        }
    }

    fn label_format(&mut self) -> Result<()> {
        let mut seen: Vec<&str> = vec![];
        loop {
            let dst = self.expect_ident("a label name")?;
            if !valid_label_name(&dst.text) || RESERVED.contains(&dst.text.as_str()) {
                return Err(at(
                    dst.pos,
                    format!("invalid label name {}", quote(dst.text.as_bytes())),
                ));
            }
            if seen.contains(&dst.text.as_str()) {
                return Err(at(
                    dst.pos,
                    format!("label_format sets {} more than once", dst.text),
                ));
            }
            seen.push(&dst.text);
            self.expect("=")?;
            let src = self.next();
            match src.kind {
                Tok::Ident => {}
                Tok::Str => actions::check(&src.text)
                    .map_err(|e| at(src.pos, format!("invalid label_format template: {e}")))?,
                _ => {
                    return Err(at(
                        src.pos,
                        format!("expected a label name or a template, found {}", src.show()),
                    ));
                }
            }
            if !self.peek().is(",") {
                return Ok(());
            }
            self.next();
        }
    }

    fn label_items(&mut self, stage: &str) -> Result<()> {
        loop {
            let op = self.peek_at(1);
            if op.kind == Tok::Punct && matches!(op.text.as_str(), "=" | "!=" | "=~" | "!~") {
                self.matcher()?;
            } else {
                self.expect_ident(&format!("a label name for {stage}"))?;
            }
            if !self.peek().is(",") {
                return Ok(());
            }
            self.next();
        }
    }

    fn unwrap(&mut self) -> Result<()> {
        let t = self.expect_ident("the label to unwrap")?;
        if matches!(t.text.as_str(), "duration" | "duration_seconds" | "bytes")
            && self.peek().is("(")
        {
            self.next();
            self.expect_ident("the label to unwrap")?;
            self.expect(")")?;
        }
        Ok(())
    }

    fn filter_or(&mut self) -> Result<()> {
        self.filter_and()?;
        while self.peek().is_ident("or") {
            self.next();
            self.filter_and()?
        }
        Ok(())
    }

    fn filter_and(&mut self) -> Result<()> {
        self.filter_primary()?;
        loop {
            let t = self.peek();
            if t.is_ident("and") || t.is(",") {
                self.next();
            } else if t.kind != Tok::Ident || t.text == "or" || !self.starts_label_filter() {
                return Ok(());
            }
            self.filter_primary()?
        }
    }

    fn filter_primary(&mut self) -> Result<()> {
        if self.peek().is("(") {
            self.next();
            self.filter_or()?;
            self.expect(")")?;
            return Ok(());
        }
        let name = self.expect_ident("a label filter")?;
        let op = self.next();
        let text = op.text.as_str();
        if op.kind != Tok::Punct || !COMPARISONS.contains(&text) {
            return Err(at(
                op.pos,
                format!(
                    "expected a comparison after {}, found {}",
                    name.text,
                    op.show()
                ),
            ));
        }
        let t = self.peek();
        if t.is_ident("ip") {
            return Err(at(t.pos, "the ip() label filter is not supported".into()));
        }
        if t.kind == Tok::Str {
            if matches!(text, ">" | ">=" | "<" | "<=") {
                return Err(at(
                    op.pos,
                    format!(
                        "{text} compares numbers, durations or sizes, not the string {}",
                        quote(t.text.as_bytes())
                    ),
                ));
            }
            self.string_matcher(name, op, if text == "==" { "=" } else { text })?;
            return Ok(());
        }
        if t.is("-") {
            self.next();
        }
        let value = self.next();
        if value.kind != Tok::Number {
            return Err(at(
                value.pos,
                format!(
                    "expected a value after {} {text}, found {}",
                    name.text,
                    value.show()
                ),
            ));
        }
        if matches!(text, "=~" | "!~") {
            return Err(at(op.pos, format!("{text} needs a string")));
        }
        let number = value.text.as_str();
        if float(number).is_none()
            && !go_duration_ok(number)
            && model_duration(number).is_none()
            && !bytes_ok(number)
        {
            return Err(at(
                value.pos,
                format!(
                    "{} is not a number, a duration or a size",
                    quote(number.as_bytes())
                ),
            ));
        }
        Ok(())
    }

    fn range_agg(&mut self, name: &Token) -> Result<()> {
        let function = name.text.as_str();
        self.expect("(")?;
        let mut quantile = 0.0;
        if function == "quantile_over_time" {
            let t = self.next();
            if t.kind != Tok::Number {
                return Err(at(
                    t.pos,
                    format!(
                        "quantile_over_time takes the quantile first, found {}",
                        t.show()
                    ),
                ));
            }
            quantile = float(&t.text).ok_or_else(|| {
                at(
                    t.pos,
                    format!("invalid quantile {}", quote(t.text.as_bytes())),
                )
            })?;
            self.expect(",")?;
        }
        self.in_range = true;
        let log = if self.peek().is("(") {
            self.next();
            let log = self.log_parens()?;
            self.expect(")")?;
            log
        } else {
            self.log()?
        };
        self.in_range = false;
        self.expect("[")?;
        let t = self.next();
        if t.kind != Tok::Number {
            return Err(at(
                t.pos,
                format!("expected a range such as 5m, found {}", t.show()),
            ));
        }
        let range = model_duration(&t.text)
            .filter(|d| *d > 0)
            .ok_or_else(|| at(t.pos, format!("invalid range {}", quote(t.text.as_bytes()))))?;
        self.expect("]")?;
        let mut offset = 0;
        if self.peek().is_ident("offset") {
            self.next();
            if self.peek().is("-") {
                self.next();
            }
            let t = self.next();
            offset = model_duration(&t.text)
                .filter(|_| t.kind == Tok::Number)
                .ok_or_else(|| at(t.pos, format!("invalid offset {}", t.show())))?;
        }
        self.expect(")")?;
        let mut grouping = false;
        if self.peek().is_ident("by") || self.peek().is_ident("without") {
            self.grouping()?;
            grouping = true
        }
        let pos = name.pos;
        if function == "rate_counter" {
            return Err(at(
                pos,
                "rate_counter is not supported; use rate or sum_over_time".into(),
            ));
        }
        let needs = RANGE_FUNCS
            .iter()
            .find(|f| f.0 == function)
            .and_then(|f| f.1);
        if !log.unwrap && needs == Some(true) {
            return Err(at(
                pos,
                format!(
                    "{function} needs an unwrapped value, as in {function}({{...}} | unwrap latency [5m])"
                ),
            ));
        }
        if log.unwrap && needs == Some(false) {
            return Err(at(
                pos,
                format!("{function} counts lines and cannot take an unwrapped value"),
            ));
        }
        if function == "quantile_over_time" && !(0.0..=1.0).contains(&quantile) {
            return Err(at(pos, "the quantile must be between 0 and 1".into()));
        }
        if range > MAX_RANGE - offset {
            return Err(at(
                pos,
                format!(
                    "the range and offset of {function} exceed the limit; a query may read at most {}",
                    go_duration(MAX_RANGE)
                ),
            ));
        }
        if grouping && !log.unwrap && function != "absent_over_time" {
            return Err(at(
                pos,
                "grouping is only allowed on range aggregations of unwrapped values; group with sum by (...) instead".into(),
            ));
        }
        Ok(())
    }

    fn grouping(&mut self) -> Result<()> {
        self.next();
        self.expect("(")?;
        let mut seen: Vec<&str> = vec![];
        while !self.peek().is(")") {
            let t = self.next();
            if !matches!(t.kind, Tok::Ident | Tok::Str) {
                return Err(at(
                    t.pos,
                    format!("expected a label name, found {}", t.show()),
                ));
            }
            if seen.contains(&t.text.as_str()) {
                return Err(at(
                    t.pos,
                    format!("duplicate grouping label {}", quote(t.text.as_bytes())),
                ));
            }
            seen.push(&t.text);
            if !self.peek().is(")") {
                self.expect(",")?;
            }
        }
        self.next();
        Ok(())
    }
}

fn log_tokens(tokens: &[Token]) -> Result<Log> {
    let mut p = Parser {
        tokens,
        i: 0,
        in_range: false,
    };
    let log = p.log_parens()?;
    let t = p.peek();
    if t.kind != Tok::Eof {
        return Err(at(
            t.pos,
            format!("unexpected {} after the log query", t.show()),
        ));
    }
    Ok(log)
}

fn reserved(name: &str) -> bool {
    name.strip_prefix("__logql_")
        .and_then(|rest| rest.strip_suffix("__"))
        .is_some_and(|digits| !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()))
}

// Refuses what Go's parser refuses, and tells a log query (true) from a metric query.
pub(super) fn check(query: &str) -> Result<bool> {
    too_long(query)?;
    let tokens = lex(query)?;
    let first = tokens.iter().position(|t| !t.is("(")).unwrap_or(0);
    if tokens[first].is("{") {
        log_tokens(&tokens)?;
        return Ok(true);
    }
    let mut i = 0;
    while i < tokens.len() {
        let t = &tokens[i];
        if t.is("{") {
            return Err(at(
                t.pos,
                "a stream selector can only appear in a log query or inside a range aggregation such as count_over_time({...}[5m])".into(),
            ));
        }
        if t.kind == Tok::Ident {
            if reserved(&t.text) {
                return Err(at(t.pos, "reserved selector name".into()));
            }
            if RANGE_FUNCS.iter().any(|f| f.0 == t.text) && tokens[i + 1].is("(") {
                let mut p = Parser {
                    tokens: &tokens,
                    i: i + 1,
                    in_range: false,
                };
                p.range_agg(t)?;
                i = p.i - 1
            }
        }
        i += 1
    }
    Ok(false)
}

// A selector of a metadata request: false for a blank one, which selects nothing.
pub(super) fn check_selector(query: &str) -> Result<bool> {
    if query
        .trim_matches([' ', '\t', '\n', '\r', '\x0b', '\x0c', '\u{85}', '\u{a0}'])
        .is_empty()
    {
        return Ok(false);
    }
    too_long(query)?;
    if log_tokens(&lex(query)?)?.stages > 0 {
        return Err(err(400, "expected a stream selector without a pipeline"));
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn refused(query: &str) -> String {
        check(query).err().map(|e| e.1).unwrap_or_default()
    }

    #[test]
    fn go_parse_errors() {
        for (query, want) in [
            (
                "{",
                "parse error at position 2: expected a label name, found end of query",
            ),
            (
                "{}",
                "parse error at position 1: a stream selector needs at least one label matcher",
            ),
            (
                "{a=\"b\"",
                "parse error at position 7: expected \",\" or \"}\" in the stream selector, found end of query",
            ),
            (
                "{a=\"b\"} | json | line_format \"{{\"",
                "parse error at position 30: invalid line_format template: template: :1: unclosed action",
            ),
            (
                "{a=~\"(a\"}",
                "parse error at position 5: invalid regular expression \"(a\": error parsing regexp: missing closing ): `(a`",
            ),
            (
                "{a=\"b\"} | x > \"1\"",
                "parse error at position 13: > compares numbers, durations or sizes, not the string \"1\"",
            ),
            (
                "{a=\"b\"} | x > 1q",
                "parse error at position 15: \"1q\" is not a number, a duration or a size",
            ),
            (
                "{a=\"b\"} x",
                "parse error at position 9: unexpected \"x\" after the log query",
            ),
            (
                "sum_over_time({a=\"b\"}[5m])",
                "parse error at position 1: sum_over_time needs an unwrapped value, as in sum_over_time({...} | unwrap latency [5m])",
            ),
            (
                "count_over_time({a=\"b\"}[5x])",
                "parse error at position 25: invalid range \"5x\"",
            ),
            (
                "temp{a=\"b\"}",
                "parse error at position 5: a stream selector can only appear in a log query or inside a range aggregation such as count_over_time({...}[5m])",
            ),
            (
                "{a=\"b\"} |= $x",
                "parse error at position 12: $x is a variable the client should have replaced",
            ),
        ] {
            assert_eq!(refused(query), want, "{query}");
        }
        for query in [
            "{a=\"b\"}",
            "({a=\"b\"} |= `x` or \"y\" | logfmt --strict --keep-empty a, b=\"c\" | d > 5m and e = \"f\")",
            "sum by (a) (rate({a=~\".+\"} | json x=\"a.b[0]\" | unwrap bytes(x) | x > 1KB [5m] offset 1h))",
        ] {
            assert_eq!(refused(query), "", "{query}");
        }
    }
}
