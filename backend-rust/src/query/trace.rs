//! TraceQL over Traceway's spans. Tempo is AGPL, so the parser and evaluator are
//! Traceway's own. SQL narrows what is read to the traces that can match; every
//! span is then checked here, against the stored OTLP payload.
mod ast;
mod compare;
mod eval;
mod lex;
mod metrics;
mod parse;
mod plan;
mod spans;
mod value;

#[cfg(test)]
mod tests;

use crate::query::loki::go_duration;
use chrono::{DateTime, TimeDelta, Utc};
use compare::*;
use eval::*;
use lex::*;
use metrics::*;
use opentelemetry_proto::tonic::common::v1::{
    AnyValue, InstrumentationScope, KeyValue, any_value::Value as Field,
};
use opentelemetry_proto::tonic::trace::v1 as pb;
use parse::{COMPARISON_OPS, go_regex, normalize_trace_id, walk_attributes};
use regex::Regex;
use spans::*;
use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering as AtomicOrdering};
use std::time::{Duration, Instant};

pub use ast::*;
pub use eval::{Bound, Selected};
pub use metrics::{Label, Metrics, MetricsRequest, MetricsResult, Sample, Series, validate_range};
pub use parse::parse;
pub use plan::*;
pub use spans::{Span, SpanRow, Trace, TraceBuilder};
pub use value::*;

pub const QUERY_TIMEOUT: Duration = Duration::from_secs(30);

/// Bounds the text of a query, as PromQL's does.
pub const MAX_QUERY_LENGTH: usize = 16 << 10;

/// The longest range a query may read.
pub const MAX_RANGE: TimeDelta = TimeDelta::hours(721);

pub const MAX_POINTS_PER_SERIES: i64 = 11_000;

/// How far either side of the range the spans of a matching trace are looked
/// for.
pub const TRACE_MARGIN: TimeDelta = TimeDelta::hours(24);

pub const MAX_SPANS_READ: usize = 5_000_000;
pub const MAX_TRACE_SPANS: usize = 100_000;
pub const MAX_SERIES: usize = 10_000;
pub const MAX_TRACE_BYTES: i64 = 64 << 20;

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

/// What Go's context carries for a query: the time it must end by and whether
/// the caller gave up on it.
#[derive(Clone, Debug, Default)]
pub struct Ctx {
    pub deadline: Option<Instant>,
    pub canceled: Option<Arc<AtomicBool>>,
}

impl Ctx {
    pub fn background() -> Ctx {
        Ctx::default()
    }

    pub fn with_timeout(timeout: Duration) -> Ctx {
        Ctx {
            deadline: Some(Instant::now() + timeout),
            canceled: None,
        }
    }

    /// A context that ends when `canceled` is set.
    pub fn with_cancel(mut self, canceled: Arc<AtomicBool>) -> Ctx {
        self.canceled = Some(canceled);
        self
    }

    fn timed_out(&self) -> bool {
        self.deadline.is_some_and(|d| Instant::now() >= d)
    }

    fn is_canceled(&self) -> bool {
        self.canceled
            .as_ref()
            .is_some_and(|c| c.load(AtomicOrdering::Relaxed))
    }

    pub fn done(&self) -> bool {
        self.timed_out() || self.is_canceled()
    }

    pub fn check(&self) -> Result<(), Error> {
        if self.timed_out() {
            return Err(Error {
                kind: ErrorType::Timeout,
                message: format!(
                    "the query timed out after {}; shorten the range or add conditions",
                    go_duration(QUERY_TIMEOUT.as_nanos() as i64)
                ),
            });
        }
        if self.is_canceled() {
            return Err(Error {
                kind: ErrorType::Canceled,
                message: "the request was canceled".into(),
            });
        }
        Ok(())
    }
}
