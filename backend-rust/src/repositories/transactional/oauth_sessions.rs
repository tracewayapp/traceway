//! Sign-ins through another provider that were started and not finished.

use rusqlite::{OptionalExtension, Result, params, types::Value};

use crate::Connection;

pub fn delete_expired(db: &Connection, at: &str) -> Result<()> {
    db.execute("DELETE FROM oauth_sessions WHERE expires_at<=?", [at])?;
    Ok(())
}

pub fn insert(db: &Connection, id: &str, data: &[u8], expires_at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO oauth_sessions(id,data,expires_at) VALUES(?,?,?)",
        params![id, data, expires_at],
    )?;
    Ok(())
}

/// Removes a sign-in and returns its data, if it has not expired `at` this time.
pub fn take(db: &Connection, id: &str, at: &str) -> Result<Option<Value>> {
    db.query_row(
        "DELETE FROM oauth_sessions WHERE id=? AND expires_at>? RETURNING data",
        params![id, at],
        |row| row.get(0),
    )
    .optional()
}

/// Deletes what expired before a time, and tells how much that was.
pub fn prune(db: &Connection, before: &str) -> Result<usize> {
    db.execute("DELETE FROM oauth_sessions WHERE expires_at < ?", [before])
}
