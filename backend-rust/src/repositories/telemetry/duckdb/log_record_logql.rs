pub use crate::repositories::telemetry::embedded::log_record_logql::*;

/// The nanoseconds a stored time is exact to: DuckDB keeps microseconds.
pub const PRECISION: i64 = 1000;

/// Reads a value of a JSON column.
pub const EXTRACT: &str = "json_extract_string";

/// How long the text of a record is.
pub const BYTES: &str = "strlen(body)";

/// The number of the bucket a record is in.
pub fn bucket(origin: i64, width: i64) -> String {
    format!("CAST((epoch_ns(timestamp)-({origin})+{width}-1)//{width} AS BIGINT)")
}
