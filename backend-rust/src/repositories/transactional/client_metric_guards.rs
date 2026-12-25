//! What the guards of client metrics admitted, which the replicas of a deployment share.

use rusqlite::{Result, params};

use crate::Connection;

/// An entry of a guard, stored under its day.
pub struct NewEntry<'a> {
    pub project: &'a str,
    pub day: i64,
    pub scope: &'a str,
    pub value: &'a str,
}

pub fn insert(tx: &Connection, entry: &NewEntry, at: &str) -> Result<()> {
    tx.execute(
        "INSERT INTO client_metric_guard_entries(project_id,day,scope,value,created_at)
        VALUES(?,?,?,?,?) ON CONFLICT(project_id,day,scope,value) DO NOTHING",
        params![entry.project, entry.day, entry.scope, entry.value, at],
    )?;
    Ok(())
}

/// Forgets the entries before a day. The ones of day 0 stay.
pub fn delete_before(tx: &Connection, day: i64) -> Result<()> {
    let sql = "DELETE FROM client_metric_guard_entries WHERE day>0 AND day<?";
    tx.execute(sql, [day])?;
    Ok(())
}

/// The project, scope and value of what was admitted for a day, or for all of them, after a time.
pub fn since(tx: &Connection, day: i64, time: &str) -> Result<Vec<(String, String, String)>> {
    tx.prepare(
        "SELECT project_id,scope,value FROM client_metric_guard_entries
        WHERE day IN (0,?) AND created_at>?",
    )?
    .query_map(params![day, time], |row| {
        Ok((row.get(0)?, row.get(1)?, row.get(2)?))
    })?
    .collect()
}
