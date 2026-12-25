//! Copying the old trace tables in SQLite.

/// How exact the V2 tables keep a time, in nanoseconds.
pub const PRECISION: i64 = 1;
pub const AI_TRACES_PRECISION: i64 = 1;

/// These columns as something to order by.
pub fn comparable(columns: &str) -> String {
    columns.into()
}
