//! How much one query may read, hold and return.

use std::time::{Duration, Instant};

use serde::Serialize;

use super::line::Line;
use crate::error::{Result, err};

/// The longest range, in nanoseconds. It is Loki's own default.
pub const MAX_RANGE: i64 = 721 * 3_600_000_000_000;
/// How far back the text of the lines may be searched without a label that narrows them down.
pub const MAX_UNSCOPED_SEARCH: i64 = (24 * 3600 + 300) * 1_000_000_000;
pub const MAX_LINES: usize = 5_000_000;
pub const MAX_SERIES: usize = 50_000;
/// The most samples the range aggregations of a query may make.
pub const MAX_POINTS: usize = 10_000_000;
/// The most points in one series.
pub const MAX_STEPS: i64 = 11_000;
/// The most groups SQL counts lines in.
pub const MAX_GROUPS: usize = 100_000;
pub const MAX_BYTES: usize = 32 << 20;
pub const TIMEOUT: Duration = Duration::from_secs(30);
pub const TIMED_OUT: &str =
    "the query timed out after 30s; shorten the range or narrow the stream selector";

/// What a query read.
#[derive(Default)]
pub struct Stats {
    lines: usize,
    bytes: usize,
}

#[derive(Default, Serialize)]
pub struct Summary {
    summary: SummaryFields,
}

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct SummaryFields {
    bytes_processed_per_second: u64,
    lines_processed_per_second: u64,
    total_bytes_processed: usize,
    total_lines_processed: usize,
    exec_time: f64,
    total_entries_returned: usize,
}

impl Stats {
    pub fn add(&mut self, lines: usize, bytes: usize) -> Result<()> {
        self.lines += lines;
        self.bytes += bytes;
        if self.lines <= MAX_LINES {
            return Ok(());
        }
        Err(err(
            400,
            &format!(
                "the query would read more than {MAX_LINES} log lines; shorten the range or narrow the stream selector"
            ),
        ))
    }

    /// How many lines may still be read, and the one that is too many.
    pub fn left(&self) -> usize {
        MAX_LINES.saturating_sub(self.lines) + 1
    }

    pub fn summary(&self, started: Instant, returned: usize) -> Summary {
        let seconds = started.elapsed().as_secs_f64();
        let per_second = |count: usize| match seconds {
            0. => 0,
            _ => (count as f64 / seconds) as u64,
        };
        Summary {
            summary: SummaryFields {
                bytes_processed_per_second: per_second(self.bytes),
                lines_processed_per_second: per_second(self.lines),
                total_bytes_processed: self.bytes,
                total_lines_processed: self.lines,
                exec_time: seconds,
                total_entries_returned: returned,
            },
        }
    }
}

/// The room left in a response of log lines, about as they are written in JSON.
pub struct Budget(usize);

impl Budget {
    pub fn new() -> Self {
        Self(MAX_BYTES)
    }

    pub fn take(&mut self, line: &Line) -> Result<()> {
        self.spend(size(&line.body))?;
        self.take_labels(line)
    }

    /// Takes the room of a line without its text.
    pub fn take_labels(&mut self, line: &Line) -> Result<()> {
        let labels = line.labels.iter();
        let labels: usize = labels.map(|(k, v)| 64 + size(k) + size(&v.value)).sum();
        self.spend(256 + labels)
    }

    fn spend(&mut self, bytes: usize) -> Result<()> {
        let left = self.0.checked_sub(bytes);
        self.0 = left.ok_or_else(|| {
            err(
                400,
                &format!(
                    "the log result exceeds the {} MiB response budget; reduce the limit, shorten the range or return fewer labels",
                    MAX_BYTES >> 20
                ),
            )
        })?;
        Ok(())
    }
}

fn size(text: &str) -> usize {
    let escapes = text.bytes().map(|b| match b {
        b'"' | b'\\' => 1,
        0..b' ' => 5,
        _ => 0,
    });
    text.len() + escapes.sum::<usize>()
}

#[cfg(test)]
mod tests {
    use super::{MAX_LINES, Stats};

    #[test]
    fn a_query_reads_a_bounded_number_of_lines() {
        let mut stats = Stats::default();
        assert!(stats.add(MAX_LINES, 0).is_ok());
        assert_eq!(stats.left(), 1);
        assert_eq!(stats.add(1, 0).unwrap_err().status(), 400);
    }
}
