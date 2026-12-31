//! What reading LogQL and TraceQL has in common.

use std::fmt;

use promql_parser::util::unquote_string;

use crate::error::{Error, err};

/// A refusal of the query for what it says at a byte of it.
pub fn refused(at: usize, reason: impl fmt::Display) -> Error {
    err(
        400,
        &format!("parse error at position {}: {reason}", at + 1),
    )
}

/// The value of the double-quoted string `text` begins with, and its length in the query.
pub fn quoted(text: &str) -> Result<(String, usize), String> {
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
