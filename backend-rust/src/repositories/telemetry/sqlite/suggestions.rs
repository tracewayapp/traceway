pub use crate::repositories::telemetry::embedded::suggestions::{SEARCH, values};

/// Selects the keys in `column`, after `prefix`.
pub fn keys(column: &str, prefix: &str, from: &str) -> String {
    format!(
        "SELECT '{prefix}'||attr.key AS candidate
                    FROM (SELECT {column} AS attrs {from}) scoped,json_each(scoped.attrs) AS attr"
    )
}
