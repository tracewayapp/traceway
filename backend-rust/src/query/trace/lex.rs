use super::*;
use crate::query::units;
use promql_parser::util::unquote_string;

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
                            "an attribute name must follow {:?}",
                            format!("{word}.")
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
                        "an intrinsic name must follow {:?}",
                        format!("{word}:")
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
                return Err(at(format!("unexpected character {r:?}")));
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
                unquote_string(&s[..=i]).map_err(|_| format!("invalid string {}", &s[..=i]))?;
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
        let d =
            units::duration(&s[..n]).ok_or_else(|| format!("invalid duration {:?}", &s[..n]))?;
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
            .ok_or_else(|| format!("integer {:?} out of range", text))?;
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
        .ok_or_else(|| format!("invalid number {:?}", text))?;
    let mut tok = Token::new(Tok::Float, text, 0);
    tok.f = f;
    Ok((tok, n))
}
