//! Endpoints that are expected to be slow, and by how much.

#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;

use crate::{db::telemetry, error::Result};

/// By how many milliseconds `endpoint` may be slower than others, and why.
pub fn find(
    db: &telemetry::Connection,
    project: &str,
    endpoint: &str,
) -> Result<Option<(u32, String)>> {
    let marked = db
        .query_row(
            "SELECT offset_ms,reason FROM slow_endpoints WHERE project_id=? AND endpoint=?",
            [project, endpoint],
            |row| Ok((row.get::<_, u32>(0)?, row.get::<_, String>(1)?)),
        )
        .optional()?;
    Ok(marked)
}

pub fn save(
    db: &telemetry::Connection,
    project: &str,
    endpoint: &str,
    offset_ms: u32,
    reason: &str,
) -> Result<()> {
    db.execute(
        "INSERT OR REPLACE INTO slow_endpoints(project_id,endpoint,offset_ms,reason) VALUES(?,?,?,?)",
        telemetry::params![project, endpoint, offset_ms, reason],
    )?;
    Ok(())
}
