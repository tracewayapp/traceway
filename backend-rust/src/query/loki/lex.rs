//! The words of a LogQL query.

use std::{fmt, sync::LazyLock};

use promql_parser::util::unquote_string;
use regex::Regex;

use crate::error::{Error, Result, err};

const SIGNS: [&str; 29] = [
    "|=", "|~", "|>", "!=", "!~", "!>", "=~", "==", ">=", "<=", "{", "}", "(", ")", "[", "]", ",",
    "=", "|", ">", "<", "+", "-", "*", "/", "%", "^", ":", "@",
];

#[derive(Clone, Debug, PartialEq)]
pub enum Word<'a> {
    End,
    Name(&'a str),
    Text(String),
    /// A number, a duration or a size.
    Number(&'a str),
    Sign(&'static str),
}

/// How an error message names the word.
impl fmt::Display for Word<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::End => f.write_str("the end of the query"),
            Self::Text(text) => write!(f, "{text:?}"),
            Self::Name(text) | Self::Number(text) => write!(f, "{text:?}"),
            Self::Sign(sign) => write!(f, "{sign:?}"),
        }
    }
}

/// A word and the bytes of the query it stands at.
#[derive(Debug)]
pub struct Token<'a> {
    pub word: Word<'a>,
    pub start: usize,
    pub end: usize,
}

impl Token<'_> {
    pub fn is(&self, sign: &str) -> bool {
        matches!(self.word, Word::Sign(s) if s == sign)
    }

    pub fn is_name(&self, name: &str) -> bool {
        matches!(self.word, Word::Name(n) if n == name)
    }
}

/// A refusal of the query for what it says at a byte of it.
pub fn refused(at: usize, reason: impl fmt::Display) -> Error {
    err(
        400,
        &format!("parse error at position {}: {reason}", at + 1),
    )
}

/// The value of the double-quoted string `text` begins with, and its length in the query.
pub fn quoted(text: &str) -> std::result::Result<(String, usize), String> {
    let mut escaped = false;
    for (i, c) in text.char_indices().skip(1) {
        match c {
            _ if escaped => escaped = false,
            '\\' => escaped = true,
            '\n' => break,
            '"' => {
                let literal = &text[..=i];
                return unquote_string(literal)
                    .map(|value| (value, literal.len()))
                    .map_err(|_| format!("invalid string {literal}"));
            }
            _ => {}
        }
    }
    Err("unterminated string".into())
}

/// What is wrong with a `$variable` that is still in the query.
pub fn unknown_variable(name: &str) -> String {
    format!(
        "{name} is not a variable anything replaced; a dashboard query can use $__interval, $__auto, $__rate_interval and $__range"
    )
}

fn starts_number(text: &str) -> bool {
    let digits = text.strip_prefix('.').unwrap_or(text);
    digits.starts_with(|c: char| c.is_ascii_digit())
}

/// Splits a query into its words, the last of which is `Word::End`.
pub fn lex(query: &str) -> Result<Vec<Token<'_>>> {
    static NUMBER: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^(?:[0-9.]+[eE][-+])?[0-9A-Za-z.]+(?:[\u{b5}\u{3bc}]s)?").unwrap()
    });
    let mut tokens = vec![];
    let mut start = 0;
    while let Some(c) = query[start..].chars().next() {
        let rest = &query[start..];
        let run = |stop: fn(char) -> bool| rest.find(stop).unwrap_or(rest.len());
        let (word, length) = match c {
            ' ' | '\t' | '\n' | '\r' => {
                start += 1;
                continue;
            }
            '#' => {
                start += run(|c| c == '\n');
                continue;
            }
            '"' => {
                let (value, length) = quoted(rest).map_err(|e| refused(start, e))?;
                (Word::Text(value), length)
            }
            '`' => {
                let end = rest[1..].find('`');
                let end = end.ok_or_else(|| refused(start, "unterminated raw string"))? + 1;
                (Word::Text(rest[1..end].to_owned()), end + 1)
            }
            _ if starts_number(rest) => {
                let number = NUMBER.find(rest).map_or(&rest[..1], |m| m.as_str());
                (Word::Number(number), number.len())
            }
            '_' | 'a'..='z' | 'A'..='Z' => {
                let length = run(|c| !(c.is_ascii_alphanumeric() || matches!(c, '_' | ':')));
                (Word::Name(&rest[..length]), length)
            }
            '$' => {
                let name = rest[1..].find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'));
                let name = &rest[..name.map_or(rest.len(), |length| length + 1)];
                return Err(refused(start, unknown_variable(name)));
            }
            _ => {
                let sign = SIGNS.iter().find(|sign| rest.starts_with(**sign));
                let sign =
                    sign.ok_or_else(|| refused(start, format!("unexpected character {c:?}")))?;
                (Word::Sign(sign), sign.len())
            }
        };
        let end = start + length;
        tokens.push(Token { word, start, end });
        start = end;
    }
    tokens.push(Token {
        word: Word::End,
        start,
        end: start,
    });
    Ok(tokens)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn numbers_keep_their_unit_and_exponent() {
        let words = |query: &'static str| -> Vec<Word<'static>> {
            let tokens = lex(query).unwrap();
            tokens.into_iter().map(|token| token.word).collect()
        };
        assert_eq!(
            words("1h30m .5 -1e-5 10\u{b5}s 1.5KiB # not me"),
            [
                Word::Number("1h30m"),
                Word::Number(".5"),
                Word::Sign("-"),
                Word::Number("1e-5"),
                Word::Number("10\u{b5}s"),
                Word::Number("1.5KiB"),
                Word::End,
            ]
        );
    }
}
