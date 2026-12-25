pub use crate::repositories::telemetry::embedded::attributes::{any_value, test};

/// The value of an attribute that `json_each` found.
pub const VALUE: &str = "json_extract_string(attr.value,'$')";
