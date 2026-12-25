//! Splits a TraceQL query into tokens.

use std::fmt;

use super::ast::{Attribute, Intrinsic, Scope, Source};
use crate::{
    error::Result,
    query::{
        lexical::{quoted, refused},
        units,
    },
};

#[derive(Clone, PartialEq, Debug)]
pub enum Kind {
    End,
    Word,
    Sign,
    Attribute(Attribute),
    Text(String),
    Integer(i64),
    /// 2^63, which only fits an integer with a minus before it.
    Smallest,
    Float(f64),
    /// In nanoseconds.
    Duration(i64),
}

#[derive(Clone, PartialEq, Debug)]
pub struct Token<'a> {
    pub kind: Kind,
    /// The token as the query writes it.
    pub text: &'a str,
    pub start: usize,
}

impl Token<'_> {
    pub fn is(&self, sign: &str) -> bool {
        self.kind == Kind::Sign && self.text == sign
    }

    pub fn is_word(&self, word: &str) -> bool {
        self.kind == Kind::Word && self.text == word
    }
}

impl fmt::Display for Token<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self.kind {
            Kind::End => f.write_str("the end of the query"),
            _ => write!(f, "{:?}", self.text),
        }
    }
}

/// Longest first, so that none is taken for the beginning of another.
const SIGNS: &[&str] = &[
    "!>>", "!<<", "&>>", "&<<", ">>", "<<", ">=", "<=", "!=", "=~", "!~", "&&", "||", "!>", "!<",
    "&>", "&<", "&~", "=", ">", "<", "!", "~", "{", "}", "(", ")", "[", "]", ",", "|", "+", "-",
    "*", "/", "%", "^",
];
const INTRINSIC_SCOPES: [&str; 5] = ["span", "trace", "event", "link", "instrumentation"];

type Read<T> = std::result::Result<T, String>;

/// The tokens of a query, the last of which is `Kind::End`.
pub fn lex(query: &str) -> Result<Vec<Token<'_>>> {
    let mut tokens = vec![];
    let mut rest = query.trim_start();
    while !rest.is_empty() {
        let start = query.len() - rest.len();
        let (kind, length) = token(rest).map_err(|reason| refused(start, reason))?;
        tokens.push(Token {
            kind,
            text: &rest[..length],
            start,
        });
        rest = rest[length..].trim_start();
    }
    tokens.push(Token {
        kind: Kind::End,
        text: "",
        start: query.len(),
    });
    Ok(tokens)
}

fn token(text: &str) -> Read<(Kind, usize)> {
    let first = text.as_bytes()[0];
    if matches!(first, b'"' | b'`') {
        return string(text).map(|(value, length)| (Kind::Text(value), length));
    }
    if first.is_ascii_digit() || starts_decimal(text) {
        return number(text);
    }
    if first == b'.' {
        return tag(Scope::Any, text, 1);
    }
    let length = word_length(text);
    if length > 0 {
        return word(text, length);
    }
    let sign = SIGNS.iter().find(|sign| text.starts_with(**sign));
    sign.map(|sign| (Kind::Sign, sign.len())).ok_or_else(|| {
        let first = text.chars().next().unwrap_or_default();
        format!("unexpected character {first:?}")
    })
}

/// How long the word is that `text` begins with. One does not begin with a digit.
fn word_length(text: &str) -> usize {
    text.find(|c: char| c != '_' && !c.is_ascii_alphanumeric())
        .unwrap_or(text.len())
}

fn word(text: &str, length: usize) -> Read<(Kind, usize)> {
    let (word, after) = text.split_at(length);
    if after.starts_with('.') {
        if word == "parent" {
            return Err(
                "the attributes of a parent are not supported; relate spans with an operator, such as { ... } > { ... }"
                    .into(),
            );
        }
        if let Some(scope) = Scope::named(word) {
            return tag(scope, text, length + 1);
        }
    }
    if let Some(name) = after.strip_prefix(':')
        && INTRINSIC_SCOPES.contains(&word)
    {
        let name = &name[..word_length(name)];
        let end = length + 1 + name.len();
        let written = &text[..end];
        let intrinsic = Intrinsic::named(Some(word), name)
            .ok_or_else(|| format!("unknown intrinsic {written}"))?;
        return Ok((attribute(Source::Intrinsic(intrinsic), written), end));
    }
    Ok((Kind::Word, length))
}

fn attribute(source: Source, text: &str) -> Kind {
    Kind::Attribute(Attribute {
        source,
        text: text.to_owned(),
    })
}

/// An attribute whose name begins `at` a byte of the text.
fn tag(scope: Scope, text: &str, at: usize) -> Read<(Kind, usize)> {
    let name = &text[at..];
    let (name, length) = if name.starts_with('"') {
        quoted(name)?
    } else {
        let length = name.find(|c| !is_in_name(c)).unwrap_or(name.len());
        (name[..length].to_owned(), length)
    };
    if name.is_empty() {
        return Err(format!("an attribute name must follow {:?}", &text[..at]));
    }
    let end = at + length;
    Ok((attribute(Source::Tag(scope, name), &text[..end]), end))
}

/// Whether the character can be in the name of an attribute without quotes: all but spaces and what
/// ends an expression can.
fn is_in_name(c: char) -> bool {
    !c.is_whitespace() && !r#"{}()=~!<>&|^,""#.contains(c)
}

fn string(text: &str) -> Read<(String, usize)> {
    match text.strip_prefix('`') {
        Some(raw) => {
            let (raw, _) = raw.split_once('`').ok_or("unterminated string")?;
            Ok((raw.to_owned(), raw.len() + 2))
        }
        None => quoted(text),
    }
}

/// Whether `text` begins with a number such as `.5` and not with an attribute such as `.5xx`.
fn starts_decimal(text: &str) -> bool {
    let decimal = text.strip_prefix('.');
    if !decimal.is_some_and(|digits| digits.starts_with(|c: char| c.is_ascii_digit())) {
        return false;
    }
    number(text).is_ok_and(|(_, length)| {
        text[length..]
            .chars()
            .next()
            .is_none_or(|next| !is_in_name(next) || matches!(next, '+' | '-' | '*' | '/' | '%'))
    })
}

fn number(text: &str) -> Read<(Kind, usize)> {
    let digits = |text: &str| {
        let end = text.find(|c: char| !c.is_ascii_digit());
        end.unwrap_or(text.len())
    };
    let mantissa = text.find(|c: char| !c.is_ascii_digit() && !matches!(c, '.' | '_'));
    let mut length = mantissa.unwrap_or(text.len());
    let after = &text[length..];
    let exponent = after.strip_prefix(['e', 'E']).map(|exponent| {
        let unsigned = exponent.strip_prefix(['-', '+']).unwrap_or(exponent);
        (after.len() - unsigned.len(), digits(unsigned))
    });
    if let Some((sign, digits @ 1..)) = exponent {
        length += sign + digits;
    } else if after.starts_with(|c: char| c == 'µ' || c.is_ascii_alphabetic()) {
        let unit = |c: char| c == 'µ' || c == '.' || c.is_ascii_alphanumeric();
        length += after.find(|c| !unit(c)).unwrap_or(after.len());
        let written = &text[..length];
        let duration = units::duration(written);
        let duration = duration.ok_or_else(|| format!("invalid duration {written:?}"))?;
        return Ok((Kind::Duration(duration), length));
    }
    let written = &text[..length];
    let plain = written.replace('_', "");
    let kind = if plain.contains(['.', 'e', 'E']) {
        let float: Option<f64> = plain.parse().ok();
        let float = float.filter(|float| float.is_finite());
        Kind::Float(float.ok_or_else(|| format!("invalid number {written:?}"))?)
    } else {
        match plain.parse::<u64>() {
            Ok(number) if number == i64::MIN.unsigned_abs() => Kind::Smallest,
            number => {
                let number = number.ok().and_then(|number| i64::try_from(number).ok());
                Kind::Integer(number.ok_or_else(|| format!("integer {written:?} out of range"))?)
            }
        }
    };
    Ok((kind, length))
}

#[cfg(test)]
mod tests {
    use super::{Kind, lex};

    #[test]
    fn numbers_and_durations() {
        const HOUR: i64 = 3_600_000_000_000;
        for (text, want) in [
            ("1w1d1h30m", Kind::Duration(193 * HOUR + HOUR / 2)),
            ("1y", Kind::Duration(365 * 24 * HOUR)),
            ("1.5s", Kind::Duration(1_500_000_000)),
            (".5", Kind::Float(0.5)),
            ("1_000", Kind::Integer(1000)),
            ("1e3", Kind::Float(1000.)),
            ("9223372036854775808", Kind::Smallest),
        ] {
            let tokens = lex(text).unwrap();
            assert_eq!((tokens.len(), &tokens[0].kind), (2, &want), "{text}");
        }
        for text in ["1x", "9223372036854775809", "1e999", "1.2.3"] {
            assert!(lex(text).is_err(), "{text}");
        }
        assert!(matches!(lex(".5xx").unwrap()[0].kind, Kind::Attribute(_)));
    }
}
