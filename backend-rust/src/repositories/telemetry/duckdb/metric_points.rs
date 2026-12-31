pub use crate::repositories::telemetry::embedded::metric_points::*;

/// The last value of a group.
pub const LAST: &str = "arg_max(value,recorded_at)";

/// The buckets of a metric that is not grouped are read as those of others.
pub fn by_bucket(_: &str, _: &str, _: i64) -> Option<String> {
    None
}
