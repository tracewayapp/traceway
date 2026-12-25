//! Drawing a service map.

/// How many spans a map reads before it samples. SQLite reads them far slower than the others.
pub const BUDGET: i64 = 500_000;
