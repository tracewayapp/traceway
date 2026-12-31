pub use crate::repositories::telemetry::embedded::otel_span_traceql::*;
use crate::repositories::telemetry::otel_span_traceql::Dialect;

pub const DIALECT: Dialect = Dialect {
    attribute: "json_extract_string(span_attributes, ?)",
    is_array: "starts_with(json_extract_string(span_attributes, ?), '[')",
    attribute_key: |key| format!("$.{}", serde_json::json!(key)),
    start: "start_time_unix_nano",
    columns: "trace_id, span_id, parent_span_id, duration, otlp",
    output: "trace_id, span_id, parent_span_id, duration, otlp",
    version: "otlp",
    settings: "",
};
