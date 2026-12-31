pub use crate::repositories::telemetry::embedded::metric_series::*;

/// The value of a tag.
pub const VALUE: &str = "json_extract_string(j.value,'$')";

/// The number of the step a sample is in.
pub fn bucket(seconds: i64) -> String {
    format!("CAST(floor(epoch(recorded_at)/{seconds}) AS BIGINT)")
}

/// Compares a key with a name in which an underscore stands for any character.
pub fn like(name: &str) -> (&'static str, String) {
    let pattern = name.replace('\\', "\\\\").replace('%', "\\%");
    ("LIKE ? ESCAPE '\\'", pattern)
}
