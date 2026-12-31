//! Old rows, which SQLite and DuckDB keep until they are deleted. The tables of ClickHouse have a TTL.

pub use super::store::expiry::{IN_STORE, SETTING, VACUUM, reclaim};
use crate::db::telemetry;

/// Frees up to `PAGES` pages and answers how many.
pub type Vacuum = fn(&telemetry::Connection) -> telemetry::Result<usize>;

/// Pages SQLite moves out of its file at a time.
pub const PAGES: usize = 1000;

/// The tables that are pruned, and the column that says how old a row is. `archived_exceptions` and
/// `slow_endpoints` hold what users decided, and stay.
pub const TABLES: &[(&str, &str)] = &[
    ("endpoints_v2", "recorded_at"),
    ("tasks_v2", "recorded_at"),
    ("exceptions_v2", "recorded_at"),
    ("spans_v2", "recorded_at"),
    ("ai_traces_v2", "recorded_at"),
    ("endpoints", "recorded_at"),
    ("tasks", "recorded_at"),
    ("exception_stack_traces", "recorded_at"),
    ("spans", "recorded_at"),
    ("ai_traces", "recorded_at"),
    ("metric_points", "recorded_at"),
    ("metric_histograms", "recorded_at"),
    ("metric_exemplars", "recorded_at"),
    ("session_recordings", "recorded_at"),
    ("check_results", "recorded_at"),
    ("fired_notifications", "fired_at"),
    ("log_records", "timestamp"),
    ("sessions", "started_at"),
    ("profiling_samples", "start_time"),
    ("profiles", "recorded_at"),
    ("profiling_stacks", "last_seen"),
];

/// Deletes the rows of a table from before a time, and tells how many those were.
pub fn prune(
    db: &telemetry::Connection,
    (table, column): &(&str, &str),
    before: &str,
) -> telemetry::Result<usize> {
    db.execute(&format!("DELETE FROM {table} WHERE {column} < ?"), [before])
}
