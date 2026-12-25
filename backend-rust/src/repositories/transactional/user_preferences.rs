//! How people like the dashboard: one JSON document for each group of settings.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{Connection, db::dialect::time_column};

pub fn find(db: &Connection, user: i64, key: &str) -> Result<Option<String>> {
    db.query_row(
        "SELECT value FROM user_preferences WHERE user_id=? AND pref_key=?",
        params![user, key],
        |row| row.get(0),
    )
    .optional()
}

pub fn set(db: &Connection, user: i64, key: &str, value: &Value, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO user_preferences(user_id,pref_key,value,updated_at) VALUES (?,?,?,?)
         ON CONFLICT(user_id,pref_key)
         DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
        params![user, key, value, time_column(at)],
    )?;
    Ok(())
}
