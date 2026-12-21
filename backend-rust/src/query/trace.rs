//! TraceQL over Traceway's spans. Tempo is AGPL, so the parser and evaluator are
//! Traceway's own. SQL narrows what is read to the traces that can match; every
//! span is then checked here, against the stored OTLP payload.
mod ast;
mod lex;
mod parse;
mod value;

use lex::*;
use regex::Regex;
use std::cmp::Ordering;
use std::collections::HashMap;

pub use ast::*;
pub use parse::parse;
pub use value::*;

/// Bounds the text of a query, as PromQL's does.
pub const MAX_QUERY_LENGTH: usize = 16 << 10;

const DEFAULT_COMPARE_TOP_N: usize = 10;

type Res<T> = Result<T, String>;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum ErrorType {
    BadData,
    Execution,
    Timeout,
    Canceled,
    Internal,
}

impl ErrorType {
    pub fn as_str(self) -> &'static str {
        match self {
            ErrorType::BadData => "bad_data",
            ErrorType::Execution => "execution",
            ErrorType::Timeout => "timeout",
            ErrorType::Canceled => "canceled",
            ErrorType::Internal => "internal",
        }
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct Error {
    pub kind: ErrorType,
    pub message: String,
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

pub fn bad_data(message: impl Into<String>) -> Error {
    Error {
        kind: ErrorType::BadData,
        message: message.into(),
    }
}

pub fn execution(message: impl Into<String>) -> Error {
    Error {
        kind: ErrorType::Execution,
        message: message.into(),
    }
}
