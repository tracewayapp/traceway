//! What a trace query asks of the stored spans, and a span as it reads one.

use std::fmt;

use chrono::{DateTime, TimeDelta, Utc};
use uuid::Uuid;

/// How far on either side of the range the spans of a matching trace are looked for.
pub const MARGIN: TimeDelta = TimeDelta::hours(24);

/// A time that `metrics::check_range` let through, in Unix nanoseconds.
pub fn nanoseconds(time: DateTime<Utc>) -> i64 {
    time.timestamp_nanos_opt().unwrap_or_default()
}

/// A column of the stored spans.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Column {
    Name,
    Service,
    Status,
    Kind,
    Duration,
    TraceId,
}

impl Column {
    pub fn name(self) -> &'static str {
        match self {
            Self::Name => "name",
            Self::Service => "service_name",
            Self::Status => "status_code",
            Self::Kind => "span_kind",
            Self::Duration => "duration",
            Self::TraceId => "trace_id",
        }
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub enum Operand {
    Text(String),
    Integer(i64),
}

impl fmt::Display for Operand {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Text(text) => f.write_str(text),
            Self::Integer(number) => write!(f, "{number}"),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Comparison {
    Equal,
    NotEqual,
    Less,
    LessOrEqual,
    Greater,
    GreaterOrEqual,
}

impl Comparison {
    pub fn sign(self) -> &'static str {
        match self {
            Self::Equal => "=",
            Self::NotEqual => "!=",
            Self::Less => "<",
            Self::LessOrEqual => "<=",
            Self::Greater => ">",
            Self::GreaterOrEqual => ">=",
        }
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub enum Predicate {
    /// Holds for every span.
    Any,
    Compare(Column, Comparison, Operand),
    /// Whether an attribute of the span itself has the value.
    Attribute(String, Operand),
    And(Box<Self>, Box<Self>),
    Or(Box<Self>, Box<Self>),
}

/// The spans that started after `after` and no later than `until`, and that the predicate holds
/// for.
#[derive(Clone, Debug)]
pub struct Scan {
    pub project: Uuid,
    pub after: DateTime<Utc>,
    pub until: DateTime<Utc>,
    pub predicate: Predicate,
    /// Whether to read all of their traces.
    pub whole_traces: bool,
}

/// A span as storage has it.
#[derive(Clone, Debug, Default)]
pub struct SpanRow {
    pub trace_id: String,
    pub span_id: String,
    pub parent_span_id: String,
    pub duration: i64,
    /// Orders rows of one span that took equally long.
    pub version: Vec<u8>,
    /// The `ResourceSpans` that holds the span alone.
    pub payload: Vec<u8>,
}
