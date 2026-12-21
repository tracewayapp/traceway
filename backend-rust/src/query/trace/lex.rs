use super::*;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(super) enum Tok {
    Eof,
    Ident,
    Attr,
    Str,
    Int,
    /// 1<<63 is valid only after unary minus.
    MinMagnitude,
    Float,
    Duration,
    Op,
}

#[derive(Clone, Debug)]
pub(super) struct Token {
    pub kind: Tok,
    pub text: String,
    pub pos: usize,
    /// For an attribute: the scope written before the name ("" when unscoped)
    /// and whether a colon made it an intrinsic.
    pub scope: String,
    pub intrinsic: bool,
    pub str: String,
    pub i: i64,
    pub f: f64,
}

impl Token {
    fn new(kind: Tok, text: &str, pos: usize) -> Self {
        Token {
            kind,
            text: text.into(),
            pos,
            scope: String::new(),
            intrinsic: false,
            str: String::new(),
            i: 0,
            f: 0.,
        }
    }
    pub fn is(&self, op: &str) -> bool {
        self.kind == Tok::Op && self.text == op
    }
    pub fn is_ident(&self, name: &str) -> bool {
        self.kind == Tok::Ident && self.text == name
    }
}

/// Longest first, so that a prefix is never taken for the whole operator.
const OPERATORS: &[&str] = &[
    "!>>", "!<<", "&>>", "&<<", ">>", "<<", ">=", "<=", "!=", "=~", "!~", "&&", "||", "!>", "!<",
    "&>", "&<", "&~", "=", ">", "<", "!", "~", "{", "}", "(", ")", "[", "]", ",", "|", "+", "-",
    "*", "/", "%", "^",
];

const ATTRIBUTE_SCOPES: &[&str] = &["span", "resource", "event", "link", "instrumentation"];
const INTRINSIC_SCOPES: &[&str] = &["span", "trace", "event", "link", "instrumentation"];

/// What an attribute name may hold, as in Tempo: anything but space and the
/// characters that end an expression.
fn is_attribute_rune(c: char) -> bool {
    !c.is_whitespace() && !r#"{}()=~!<>&|^,""#.contains(c)
}

fn is_word(c: u8) -> bool {
    c == b'_' || c.is_ascii_alphanumeric()
}

pub(super) fn lex(query: &str) -> Res<Vec<Token>> {
    let bytes = query.as_bytes();
    let mut tokens = vec![];
    let mut i = 0;
    loop {
        i += query[i..].len() - query[i..].trim_start().len();
        if i >= query.len() {
            tokens.push(Token::new(Tok::Eof, "", i));
            return Ok(tokens);
        }
        let start = i;
        let at = |e: String| format!("at position {start}: {e}");
        let c = bytes[i];
        if c == b'"' || c == b'`' {
            let (s, n) = lex_string(&query[i..]).map_err(at)?;
            let mut tok = Token::new(Tok::Str, &query[i..i + n], start);
            tok.str = s;
            tokens.push(tok);
            i += n;
        } else if c.is_ascii_digit() || c == b'.' && starts_decimal(&query[i..]) {
            let (mut tok, n) = lex_number(&query[i..]).map_err(at)?;
            tok.pos = start;
            tokens.push(tok);
            i += n;
        } else if c == b'.' {
            let (name, n) = lex_attribute_name(&query[i + 1..])
                .ok()
                .filter(|(name, _)| !name.is_empty())
                .ok_or_else(|| at("an attribute name must follow the dot".into()))?;
            let mut tok = Token::new(Tok::Attr, &query[i..i + 1 + n], start);
            tok.str = name;
            tokens.push(tok);
            i += 1 + n;
        } else if c == b'_' || c.is_ascii_alphabetic() {
            let j = i + bytes[i..].iter().take_while(|c| is_word(**c)).count();
            let word = &query[i..j];
            let next = bytes.get(j).copied();
            if word == "parent" && next == Some(b'.') {
                // Tempo parses parent. attributes but does not evaluate them.
                return Err(at("parent. attributes are not supported in TraceQL; relate spans with the structural operators, such as { ... } > { ... }".into()));
            } else if next == Some(b'.') && ATTRIBUTE_SCOPES.contains(&word) {
                let (name, n) = lex_attribute_name(&query[j + 1..])
                    .ok()
                    .filter(|(name, _)| !name.is_empty())
                    .ok_or_else(|| {
                        at(format!(
                            "an attribute name must follow {}",
                            go_quote(&format!("{word}."))
                        ))
                    })?;
                let mut tok = Token::new(Tok::Attr, &query[i..j + 1 + n], start);
                tok.scope = word.into();
                tok.str = name;
                tokens.push(tok);
                i = j + 1 + n;
            } else if next == Some(b':') && INTRINSIC_SCOPES.contains(&word) {
                let k = j + 1 + bytes[j + 1..].iter().take_while(|c| is_word(**c)).count();
                if k == j + 1 {
                    return Err(at(format!(
                        "an intrinsic name must follow {}",
                        go_quote(&format!("{word}:"))
                    )));
                }
                let mut tok = Token::new(Tok::Attr, &query[i..k], start);
                tok.scope = word.into();
                tok.str = query[j + 1..k].into();
                tok.intrinsic = true;
                tokens.push(tok);
                i = k;
            } else {
                tokens.push(Token::new(Tok::Ident, word, start));
                i = j;
            }
        } else {
            let Some(op) = OPERATORS.iter().find(|op| query[i..].starts_with(**op)) else {
                let r = query[i..].chars().next().unwrap_or('\u{fffd}');
                return Err(at(format!("unexpected character {}", go_quote_rune(r))));
            };
            tokens.push(Token::new(Tok::Op, op, start));
            i += op.len();
        }
    }
}

/// Reads an attribute name: a quoted string, or the attribute characters up to
/// the first that ends it.
fn lex_attribute_name(s: &str) -> Res<(String, usize)> {
    if s.starts_with('"') {
        return lex_string(s);
    }
    let n = s.find(|c| !is_attribute_rune(c)).unwrap_or(s.len());
    Ok((s[..n].into(), n))
}

fn lex_string(s: &str) -> Res<(String, usize)> {
    let bytes = s.as_bytes();
    let quote = bytes[0];
    let mut i = 1;
    while i < bytes.len() {
        if bytes[i] == b'\\' {
            if quote == b'"' {
                i += 1;
            }
        } else if bytes[i] == quote {
            if quote == b'`' {
                return Ok((s[1..i].into(), i + 1));
            }
            let value =
                go_unquote(&s[1..i]).ok_or_else(|| format!("invalid string {}", &s[..=i]))?;
            return Ok((value, i + 1));
        }
        i += 1;
    }
    Err("unterminated string".into())
}

fn starts_decimal(s: &str) -> bool {
    let bytes = s.as_bytes();
    if bytes.len() < 2 || !bytes[1].is_ascii_digit() {
        return false;
    }
    let Ok((_, n)) = lex_number(s) else {
        return false;
    };
    match s[n..].chars().next() {
        None => true,
        Some(r) => !is_attribute_rune(r) || "+-*/%".contains(r),
    }
}

pub(super) fn lex_number(s: &str) -> Res<(Token, usize)> {
    let b = s.as_bytes();
    let digit = |i: usize| b.get(i).is_some_and(u8::is_ascii_digit);
    let mut n = b
        .iter()
        .take_while(|c| c.is_ascii_digit() || **c == b'.' || **c == b'_')
        .count();
    if matches!(b.get(n), Some(b'e' | b'E'))
        && (digit(n + 1) || matches!(b.get(n + 1), Some(b'-' | b'+')) && digit(n + 2))
    {
        n += 2;
        while digit(n) {
            n += 1;
        }
    } else if b.get(n).is_some_and(u8::is_ascii_alphabetic) || s[n..].starts_with('µ') {
        // A duration: digits and units, such as 1h30m or 1.5s.
        n += s[n..]
            .find(|c: char| !(c == 'µ' || c.is_ascii_alphanumeric() || c == '.'))
            .unwrap_or(s.len() - n);
        // Prometheus additionally understands Tempo's d, w and y units.
        let d = parse_go_duration(&s[..n])
            .or_else(|| prometheus_duration(&s[..n]))
            .ok_or_else(|| format!("invalid duration {}", go_quote(&s[..n])))?;
        let mut tok = Token::new(Tok::Duration, &s[..n], 0);
        tok.i = d;
        return Ok((tok, n));
    }
    let text = &s[..n];
    let clean = text.replace('_', "");
    if !text.contains(['.', 'e', 'E']) {
        const MIN_MAGNITUDE: u64 = 1 << 63;
        let v = clean
            .parse::<u64>()
            .ok()
            .filter(|v| *v <= MIN_MAGNITUDE)
            .ok_or_else(|| format!("integer {} out of range", go_quote(text)))?;
        if v == MIN_MAGNITUDE {
            return Ok((Token::new(Tok::MinMagnitude, text, 0), n));
        }
        let mut tok = Token::new(Tok::Int, text, 0);
        tok.i = v as i64;
        return Ok((tok, n));
    }
    let f = clean
        .parse::<f64>()
        .ok()
        .filter(|f| f.is_finite())
        .ok_or_else(|| format!("invalid number {}", go_quote(text)))?;
    let mut tok = Token::new(Tok::Float, text, 0);
    tok.f = f;
    Ok((tok, n))
}

/// time.ParseDuration without a sign, in nanoseconds.
/// Go's time.ParseDuration, sign included, in nanoseconds.
pub(in crate::query) fn go_time_duration(s: &str) -> Option<i64> {
    match s.as_bytes().first() {
        Some(b'-') => parse_go_duration(&s[1..]).map(|ns| -ns),
        Some(b'+') => parse_go_duration(&s[1..]),
        _ => parse_go_duration(s),
    }
}

fn parse_go_duration(s: &str) -> Option<i64> {
    const LIMIT: u64 = 1 << 63;
    if s == "0" {
        return Some(0);
    }
    let b = s.as_bytes();
    let mut i = 0;
    let mut d = 0u64;
    if b.is_empty() {
        return None;
    }
    while i < b.len() {
        if !(b[i] == b'.' || b[i].is_ascii_digit()) {
            return None;
        }
        let mut v = 0u64;
        let whole = i;
        while i < b.len() && b[i].is_ascii_digit() {
            if v > LIMIT / 10 {
                return None;
            }
            v = v * 10 + (b[i] - b'0') as u64;
            if v > LIMIT {
                return None;
            }
            i += 1;
        }
        let pre = i != whole;
        let (mut f, mut scale, mut post) = (0u64, 1f64, false);
        if i < b.len() && b[i] == b'.' {
            i += 1;
            let fraction = i;
            let mut overflow = false;
            while i < b.len() && b[i].is_ascii_digit() {
                if !overflow {
                    if f > (LIMIT - 1) / 10 {
                        overflow = true
                    } else {
                        let y = f * 10 + (b[i] - b'0') as u64;
                        if y > LIMIT {
                            overflow = true
                        } else {
                            f = y;
                            scale *= 10.
                        }
                    }
                }
                i += 1;
            }
            post = i != fraction;
        }
        if !pre && !post {
            return None;
        }
        let unit_start = i;
        while i < b.len() && !(b[i] == b'.' || b[i].is_ascii_digit()) {
            i += 1;
        }
        let unit: u64 = match &s[unit_start..i] {
            "ns" => 1,
            "us" | "µs" | "μs" => 1_000,
            "ms" => 1_000_000,
            "s" => 1_000_000_000,
            "m" => 60_000_000_000,
            "h" => 3_600_000_000_000,
            _ => return None,
        };
        if v > LIMIT / unit {
            return None;
        }
        v *= unit;
        if f > 0 {
            v += (f as f64 * (unit as f64 / scale)) as u64;
            if v > LIMIT {
                return None;
            }
        }
        // Go's time.ParseDuration adds in a uint64 that wraps, so two halves of 2^64 make 0.
        d = d.wrapping_add(v);
        if d > LIMIT {
            return None;
        }
    }
    i64::try_from(d).ok()
}

/// Prometheus' model.ParseDuration, in nanoseconds.
fn prometheus_duration(s: &str) -> Option<i64> {
    const MS: u64 = 1_000_000;
    if s == "0" {
        return Some(0);
    }
    let b = s.as_bytes();
    let (mut i, mut dur, mut last) = (0, 0u64, 0);
    if b.is_empty() {
        return None;
    }
    while i < b.len() {
        let digits = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        let v = s[digits..i].parse::<u64>().ok()?;
        let unit = i;
        while i < b.len() && !b[i].is_ascii_digit() {
            i += 1;
        }
        let (pos, mult) = match &s[unit..i] {
            "y" => (1, 365 * 24 * 3_600_000 * MS),
            "w" => (2, 7 * 24 * 3_600_000 * MS),
            "d" => (3, 24 * 3_600_000 * MS),
            "h" => (4, 3_600_000 * MS),
            "m" => (5, 60_000 * MS),
            "s" => (6, 1000 * MS),
            "ms" => (7, MS),
            _ => return None,
        };
        if pos <= last || v > (1 << 63) / mult {
            return None;
        }
        last = pos;
        dur += v * mult;
        if dur > i64::MAX as u64 {
            return None;
        }
    }
    Some(dur as i64)
}

fn number(chars: &mut std::str::Chars, digits: usize, radix: u32) -> Option<u32> {
    let mut v = 0u32;
    for _ in 0..digits {
        v = v * radix + chars.next()?.to_digit(radix)?;
    }
    Some(v)
}

/// strconv.Unquote for the inside of a double-quoted string.
fn go_unquote(s: &str) -> Option<String> {
    let mut out = Vec::with_capacity(s.len());
    let mut chars = s.chars();
    let mut buf = [0; 4];
    while let Some(c) = chars.next() {
        if c == '\n' {
            return None;
        }
        if c != '\\' {
            out.extend_from_slice(c.encode_utf8(&mut buf).as_bytes());
            continue;
        }
        let escaped = match chars.next()? {
            'a' => '\x07',
            'b' => '\x08',
            'f' => '\x0c',
            'n' => '\n',
            'r' => '\r',
            't' => '\t',
            'v' => '\x0b',
            '\\' => '\\',
            '"' => '"',
            'x' => {
                out.push(number(&mut chars, 2, 16)? as u8);
                continue;
            }
            'u' => char::from_u32(number(&mut chars, 4, 16)?)?,
            'U' => char::from_u32(number(&mut chars, 8, 16)?)?,
            c @ '0'..='7' => {
                let v = c.to_digit(8)? * 64 + number(&mut chars, 2, 8)?;
                out.push(u8::try_from(v).ok()?);
                continue;
            }
            _ => return None,
        };
        out.extend_from_slice(escaped.encode_utf8(&mut buf).as_bytes());
    }
    Some(String::from_utf8_lossy(&out).into_owned())
}

fn quote_with(s: &str, quote: char) -> String {
    let mut out = String::from(quote);
    for c in s.chars() {
        match c {
            '\\' => out += "\\\\",
            '\x07' => out += "\\a",
            '\x08' => out += "\\b",
            '\x0c' => out += "\\f",
            '\n' => out += "\\n",
            '\r' => out += "\\r",
            '\t' => out += "\\t",
            '\x0b' => out += "\\v",
            c if c == quote => {
                out.push('\\');
                out.push(c)
            }
            c if (c as u32) < 0x20 || c == '\x7f' => out += &format!("\\x{:02x}", c as u32),
            c if c.is_control() || c.is_whitespace() && c != ' ' || c == '\u{feff}' => {
                out += &format!("\\u{:04x}", c as u32)
            }
            c => out.push(c),
        }
    }
    out.push(quote);
    out
}

/// A string as Go's %q prints it.
pub(super) fn go_quote(s: &str) -> String {
    quote_with(s, '"')
}

/// A character as Go's %q prints it.
pub(super) fn go_quote_rune(c: char) -> String {
    quote_with(c.encode_utf8(&mut [0; 4]), '\'')
}
