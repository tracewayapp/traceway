//! Giving the space of deleted rows back in DuckDB.

use crate::{db::telemetry, repositories::telemetry::expiry::Vacuum};

/// Whether the store deletes old rows itself.
pub const IN_STORE: bool = false;
/// The variable that says how long this store keeps rows, before `SQLITE_RETENTION_DAYS` does.
pub const SETTING: Option<&str> = Some("DUCKDB_RETENTION_DAYS");
pub const VACUUM: Option<Vacuum> = None;

/// Gives the space of deleted rows back.
pub fn reclaim(db: &telemetry::Connection) -> telemetry::Result<()> {
    db.execute_batch("CHECKPOINT")
}
