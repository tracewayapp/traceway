pub use crate::repositories::telemetry::embedded::log_record_logql::*;

/// The nanoseconds a stored time is exact to.
pub const PRECISION: i64 = 1;

/// Reads a value of a JSON column.
pub const EXTRACT: &str = "json_extract";

/// How long the text of a record is.
pub const BYTES: &str = "length(CAST(body AS BLOB))";

/// The number of the bucket a record is in.
pub fn bucket(origin: i64, width: i64) -> String {
    format!(
        "((CAST(strftime('%s',substr(timestamp,1,19)) AS INTEGER)*1000000000+CAST(substr(timestamp,21,9) AS INTEGER))-({origin})+{width}-1)/{width}"
    )
}
