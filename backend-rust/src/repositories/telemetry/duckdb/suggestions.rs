pub use crate::repositories::telemetry::embedded::suggestions::{SEARCH, values};

/// Selects the keys in `column`, after `prefix`.
pub fn keys(column: &str, prefix: &str, from: &str) -> String {
    format!("SELECT '{prefix}'||unnest(json_keys({column})) AS candidate {from}")
}
