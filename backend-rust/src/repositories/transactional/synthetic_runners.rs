//! The runners for browser scripts that have asked for work.

use rusqlite::{Result, params};

use crate::{Connection, db::dialect::time_column};

/// Puts a runner on record as alive.
pub fn seen(db: &Connection, name: &str, version: &str, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO synthetic_runners(name,version,first_seen_at,last_seen_at) VALUES(?,?,?3,?3)
        ON CONFLICT(name) DO UPDATE SET last_seen_at=excluded.last_seen_at,
            version=COALESCE(NULLIF(excluded.version,''),synthetic_runners.version)",
        params![name, version, time_column(at)],
    )?;
    Ok(())
}
