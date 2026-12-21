//! TraceQL over Traceway's spans. Tempo is AGPL, so the parser and evaluator are
//! Traceway's own. SQL narrows what is read to the traces that can match; every
//! span is then checked here, against the stored OTLP payload.
mod ast;
mod eval;
mod lex;
mod parse;
mod plan;
mod spans;
mod value;

use eval::*;
use lex::*;
use opentelemetry_proto::tonic::common::v1::{
    AnyValue, InstrumentationScope, KeyValue, any_value::Value as Field,
};
use opentelemetry_proto::tonic::trace::v1 as pb;
use parse::{COMPARISON_OPS, go_regex, normalize_trace_id, walk_attributes};
use regex::Regex;
use spans::*;
use std::cmp::Ordering;
use std::collections::HashMap;
use std::time::{Duration, Instant};

pub use ast::*;
pub use eval::{Bound, Selected};
pub use parse::parse;
pub use plan::*;
pub use spans::{Span, SpanRow, Trace, TraceBuilder};
pub use value::*;

pub const QUERY_TIMEOUT: Duration = Duration::from_secs(30);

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

/// What Go's context carries for a query: the time it must end by.
#[derive(Clone, Copy, Debug, Default)]
pub struct Ctx {
    pub deadline: Option<Instant>,
}

impl Ctx {
    pub fn background() -> Ctx {
        Ctx::default()
    }

    pub fn with_timeout(timeout: Duration) -> Ctx {
        Ctx {
            deadline: Some(Instant::now() + timeout),
        }
    }

    pub fn done(&self) -> bool {
        self.deadline.is_some_and(|d| Instant::now() >= d)
    }

    pub fn check(&self) -> Result<(), Error> {
        if !self.done() {
            return Ok(());
        }
        Err(Error {
            kind: ErrorType::Timeout,
            message: "the query timed out after 30s; shorten the range or add conditions".into(),
        })
    }
}
