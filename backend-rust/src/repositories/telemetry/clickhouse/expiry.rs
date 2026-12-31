//! ClickHouse deletes old rows itself, by the TTL of their table.

use crate::{db::telemetry, repositories::telemetry::expiry::Vacuum};

/// Whether the store deletes old rows itself.
pub const IN_STORE: bool = true;
/// The variable that says how long this store keeps rows, before `SQLITE_RETENTION_DAYS` does.
pub const SETTING: Option<&str> = None;
pub const VACUUM: Option<Vacuum> = None;

pub fn reclaim(_: &telemetry::Connection) -> telemetry::Result<()> {
    Ok(())
}
