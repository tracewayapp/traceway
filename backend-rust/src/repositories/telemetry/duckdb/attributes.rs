pub use crate::repositories::telemetry::embedded::attributes::{any_value, test};

/// The value of an attribute that `json_each` found.
pub const VALUE: &str = "json_extract_string(attr.value,'$')";

/// The text a column of attributes holds under `key`.
pub fn text(column: &str, key: &str) -> String {
    format!("json_extract_string({column},'$.\"{key}\"')")
}
