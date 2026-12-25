pub use crate::repositories::telemetry::embedded::grouped::list;

/// The distinct values of `column` in a group, separated by commas.
pub fn distinct(column: &str) -> String {
    format!("group_concat(DISTINCT {column})")
}
