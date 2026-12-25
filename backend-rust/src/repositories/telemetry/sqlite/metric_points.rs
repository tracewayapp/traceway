pub use crate::repositories::telemetry::embedded::metric_points::*;

/// The last value of a group. SQLite reads the value from the row max(recorded_at) found.
pub const LAST: &str = "value,max(recorded_at)";
