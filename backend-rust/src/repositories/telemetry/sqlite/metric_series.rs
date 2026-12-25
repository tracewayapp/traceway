pub use crate::repositories::telemetry::embedded::metric_series::*;

/// The value of a tag.
pub const VALUE: &str = "j.value";

/// The number of the step a sample is in.
pub fn bucket(seconds: i64) -> String {
    format!("(unixepoch(substr(recorded_at,1,19))/{seconds})")
}

/// Compares a key with a name in which an underscore stands for any character.
pub fn like(name: &str) -> (&'static str, String) {
    // LIKE ignores case in SQLite.
    let pattern = name.replace('[', "[[]").replace('*', "[*]");
    ("GLOB ?", pattern.replace('?', "[?]").replace('_', "?"))
}
