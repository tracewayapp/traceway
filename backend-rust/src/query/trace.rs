//! TraceQL over the stored spans. Tempo is under the AGPL, so none of this comes from it. SQL
//! narrows what is read to the traces that can match, and every span is then checked here against
//! the payload it was sent with.

mod ast;
mod eval;
mod lex;
mod metrics;
mod operators;
mod parse;
mod pipeline;
mod predicate;
mod read;
mod relate;
mod tree;
mod value;

#[cfg(test)]
mod fixture;

use std::time::{Duration, Instant};

use chrono::{DateTime, TimeDelta, Utc};

use crate::error::{Error, Result, err};

pub use ast::Query;
pub use metrics::{MetricsRequest, evaluate};
pub use parse::parse;

/// The longest range a query may read.
pub const MAX_RANGE: TimeDelta = TimeDelta::hours(721);
/// How far on either side of the range the spans of a matching trace are looked for.
const MARGIN: TimeDelta = TimeDelta::hours(24);

/// When a query has to be done.
#[derive(Clone, Copy, Debug)]
pub struct Deadline(Instant);

impl Deadline {
    fn after(timeout: Duration) -> Self {
        Self(Instant::now() + timeout)
    }

    fn check(self) -> Result<()> {
        if Instant::now() >= self.0 {
            return Err(timed_out());
        }
        Ok(())
    }
}

fn timed_out() -> Error {
    err(
        504,
        "the query timed out after 30s; shorten the range or add conditions",
    )
}

/// A time that `metrics::check_range` let through, in Unix nanoseconds.
fn nanoseconds(time: DateTime<Utc>) -> i64 {
    time.timestamp_nanos_opt().unwrap_or_default()
}
