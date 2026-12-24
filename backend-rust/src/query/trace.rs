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
mod storage;
mod value;

#[cfg(test)]
mod tests;

use crate::error::{Error, err, validation};
use crate::query::units::duration_text;
use chrono::{DateTime, TimeDelta, Utc};
use compare::*;
use eval::*;
use lex::*;
use metrics::*;
use opentelemetry_proto::tonic::common::v1::{
    AnyValue, InstrumentationScope, KeyValue, any_value::Value as Field,
};
use opentelemetry_proto::tonic::trace::v1 as pb;
use parse::{COMPARISON_OPS, walk_attributes};
use regex::Regex;
use spans::*;
use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};
use std::time::{Duration, Instant};

pub use ast::*;
pub use eval::{Bound, Selected};
pub use metrics::{Label, Metrics, MetricsRequest, MetricsResult};
pub use parse::parse;
pub use plan::*;
pub use spans::{Span, SpanRow, Trace, TraceBuilder};
pub use storage::evaluate;
pub use value::*;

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

pub fn bad_data(message: impl Into<String>) -> Error {
    err(400, &message.into())
}

pub fn execution(message: impl Into<String>) -> Error {
    validation(&message.into())
}

/// When a query must end.
#[derive(Clone, Copy, Debug, Default)]
pub struct Ctx {
    pub deadline: Option<Instant>,
}

impl Ctx {
    #[cfg(test)]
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
        if self.done() {
            return Err(Ctx::late());
        }
        Ok(())
    }

    fn late() -> Error {
        err(
            504,
            "the query timed out after 30s; shorten the range or add conditions",
        )
    }
}
