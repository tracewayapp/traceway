pub use crate::repositories::telemetry::embedded::span_graph::{Clock, SETTINGS, clock};

/// The attributes of a span as JSON, and the size of that.
pub const ENCODED: &str = "span_attributes";
pub const BYTES: &str = "length(CAST(encoded AS BLOB))";
