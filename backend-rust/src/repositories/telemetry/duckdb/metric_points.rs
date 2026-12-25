pub use crate::repositories::telemetry::embedded::metric_points::*;

/// The last value of a group.
pub const LAST: &str = "arg_max(value,recorded_at)";
