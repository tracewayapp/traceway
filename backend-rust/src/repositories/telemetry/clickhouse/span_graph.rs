//! Reading the graph of a trace.

use crate::db::telemetry;

/// What one trace read may cost on ClickHouse. Past it the read stops, and the graph answers
/// without what it could not read.
pub const SETTINGS: &str = " SETTINGS max_execution_time=10,max_rows_to_read=1000000,max_bytes_to_read=268435456,max_memory_usage=268435456,read_overflow_mode='throw',timeout_overflow_mode='throw'";

/// The attributes of a span as JSON, and the size of that.
pub const ENCODED: &str = "toJSONString(span_attributes)";
pub const BYTES: &str = "length(encoded)";

/// The ten seconds the reads of one trace share where the store has no settings to end them.
pub struct Clock;

pub fn clock(_: &telemetry::Connection) -> Clock {
    Clock
}
