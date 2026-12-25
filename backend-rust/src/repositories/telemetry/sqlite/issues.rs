pub use crate::repositories::telemetry::embedded::issues::{GROUPED, already_known};

/// The latest stack trace of a group.
/// SQLite reads other columns from the row MAX(recorded_at) found.
pub const STACK: &str = "stack_trace";
