//! On-call schedules: who gets the pages of a team, and when.

use rusqlite::{Result, params};
use serde_json::Value;

use crate::Connection;

/// The ids and definitions of the schedules of an organization.
pub fn definitions(db: &Connection, organization: i64) -> Result<Vec<(i64, Value)>> {
    db.prepare("SELECT id,definition FROM oncall_schedules WHERE organization_id=?")?
        .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect()
}

pub fn set_definition(db: &Connection, id: i64, definition: &Value, at: &str) -> Result<()> {
    db.execute(
        "UPDATE oncall_schedules SET definition=?,updated_at=? WHERE id=?",
        params![definition, at, id],
    )?;
    Ok(())
}
