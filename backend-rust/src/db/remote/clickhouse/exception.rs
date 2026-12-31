//! What ClickHouse says when it fails, and whether a retry may help.

use std::fmt;

use rusqlite::Error;

use crate::db::remote::Failure;

/// Timeouts, limits that are full for the moment, and replicas or a network in trouble.
const TRANSIENT_CODES: &[i32] = &[
    159, 160, 164, 202, 203, 209, 210, 236, 241, 242, 243, 252, 319, 394, 425, 999,
];
const TOO_MANY_PARTS: i32 = 252;
/// Rows, time, bytes and memory that one read may take.
const LIMIT_CODES: &[i32] = &[158, 159, 160, 241, 307, 396];

/// Longest text kept of an exception, in characters.
const MAX_TEXT: usize = 400;

pub fn unavailable(error: impl fmt::Display) -> Error {
    transient(error, false)
}

fn transient(error: impl fmt::Display, is_over_limit: bool) -> Error {
    Failure {
        message: format!("clickhouse unavailable: {error}"),
        is_transient: true,
        is_over_limit,
        ..Failure::default()
    }
    .into()
}

/// The error for an answer that holds an exception, or came with a status of failure.
pub fn exception(code: Option<&str>, status: u16, answer: &str) -> Error {
    let text = exception_text(answer);
    let code = exception_code(code, &text);
    let may_pass = match code {
        Some(code) => is_transient(code, &text),
        None => matches!(status, 429 | 502 | 503 | 504),
    };
    let text: String = readable(&text).chars().take(MAX_TEXT).collect();
    let is_over_limit = code.is_some_and(|code| LIMIT_CODES.contains(&code));
    if may_pass {
        return transient(text, is_over_limit);
    }
    Failure {
        message: text,
        is_over_limit,
        ..Failure::default()
    }
    .into()
}

/// A server before 25 may have written the names of the columns by then, and puts the exception into a
/// row after them, in the format of the answer.
fn exception_text(answer: &str) -> String {
    let last = answer.trim_end().rsplit('\n').next();
    last.filter(|line| line.starts_with('['))
        .and_then(|line| serde_json::from_str::<Vec<String>>(line).ok())
        .and_then(|row| row.into_iter().next())
        .unwrap_or_else(|| answer.to_owned())
}

/// The code of the header, else the one the text names.
fn exception_code(header: Option<&str>, text: &str) -> Option<i32> {
    let code = match header {
        Some(code) => code.trim(),
        None => text
            .split_once("Code: ")?
            .1
            .split(|c: char| !c.is_ascii_digit())
            .next()?,
    };
    code.parse().ok()
}

fn is_transient(code: i32, text: &str) -> bool {
    // One insert that spans too many partitions has the code of too many parts, and no retry fixes it.
    let is_too_wide = code == TOO_MANY_PARTS && text.contains("partitions for single INSERT block");
    TRANSIENT_CODES.contains(&code) && !is_too_wide
}

/// `Code: 60. DB::Exception: Unknown table. (UNKNOWN_TABLE) (version 25.1)` as
/// `code: 60, message: Unknown table`.
fn readable(text: &str) -> String {
    let text = text.trim();
    let Some((code, message)) = text
        .strip_prefix("Code: ")
        .and_then(|rest| rest.split_once(". "))
        .filter(|(code, _)| code.parse::<i32>().is_ok())
    else {
        return text.to_owned();
    };
    let message = message.strip_prefix("DB::Exception: ").unwrap_or(message);
    let message = without_suffix(message, " (version ", |_| true);
    let message = without_suffix(message, ". (", |name| {
        name.bytes().all(|b| b.is_ascii_uppercase() || b == b'_')
    });
    format!("code: {code}, message: {message}")
}

/// The text without a last part in parentheses that starts with `open`.
fn without_suffix<'a>(text: &'a str, open: &str, matches: impl Fn(&str) -> bool) -> &'a str {
    text.strip_suffix(')')
        .and_then(|inner| inner.rsplit_once(open))
        .filter(|(_, suffix)| matches(suffix))
        .map_or(text, |(kept, _)| kept)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exceptions_are_readable() {
        assert_eq!(
            readable(
                "Code: 60. DB::Exception: Unknown table expression identifier 'x' in scope SELECT (a). (UNKNOWN_TABLE) (version 24.8.1.1 (official build))\n"
            ),
            "code: 60, message: Unknown table expression identifier 'x' in scope SELECT (a)"
        );
        assert_eq!(readable("not an exception"), "not an exception");
    }

    #[test]
    fn an_exception_may_follow_the_names() {
        let answer = r#"["a", "b"]
["Code: 159. DB::Exception: Timeout exceeded: elapsed 1.003 seconds, maximum: 1. (TIMEOUT_EXCEEDED) (version 24.8.14.39 (official build))"]
"#;
        assert_eq!(
            readable(&exception_text(answer)),
            "code: 159, message: Timeout exceeded: elapsed 1.003 seconds, maximum: 1"
        );
        let plain = "Code: 62. DB::Exception: Syntax error";
        assert_eq!(exception_text(plain), plain);
    }

    #[test]
    fn the_code_may_be_in_the_text() {
        let text = "Code: 209. DB::NetException: Timeout";
        assert_eq!(exception_code(None, text), Some(209));
        assert_eq!(exception_code(Some("60"), text), Some(60));
        assert_eq!(exception_code(None, "oops"), None);
    }
}
