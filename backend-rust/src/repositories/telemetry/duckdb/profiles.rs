pub use crate::repositories::telemetry::embedded::profiles::JOIN;

/// The value of the label whose key it binds, or nothing.
pub const LABEL: &str = "coalesce((SELECT json_extract_string(l.value,'$') FROM json_each(s.labels) l WHERE l.key=?),'')";
