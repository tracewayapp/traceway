//! Contact methods: how a person can be paged, and the codes that prove a phone number is theirs.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row,
    db::dialect::time_column,
    models::contact_method::{ContactMethod, Verification},
    time::{display_date, now},
};

fn read(row: &Row) -> Result<ContactMethod> {
    Ok(ContactMethod {
        id: row.get("id")?,
        user_id: row.get("user_id")?,
        method_type: row.get("method_type")?,
        config: row.get("config")?,
        enabled: row.get("enabled")?,
        verified: row.get("verified")?,
        created_at: display_date(row.get("created_at")?),
    })
}

pub fn list(db: &Connection, user: i64) -> Result<Vec<ContactMethod>> {
    db.prepare("SELECT * FROM user_contact_methods WHERE user_id=? ORDER BY id")?
        .query_map([user], read)?
        .collect()
}

pub fn find(db: &Connection, user: i64, id: i64) -> Result<Option<ContactMethod>> {
    db.query_row(
        "SELECT * FROM user_contact_methods WHERE user_id=? AND id=?",
        [user, id],
        read,
    )
    .optional()
}

/// What a person decides about a contact method.
pub struct Settings<'a> {
    pub kind: &'a str,
    pub config: &'a Value,
    pub enabled: bool,
}

/// Stores a contact method and returns its id.
pub fn insert(db: &Connection, user: i64, settings: &Settings, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO user_contact_methods(user_id,method_type,config,enabled,created_at,verified)
        VALUES(?,?,?,?,?,true) RETURNING id",
        params![
            user,
            settings.kind,
            settings.config.to_string(),
            settings.enabled,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, settings: &Settings, verified: bool) -> Result<()> {
    db.execute(
        "UPDATE user_contact_methods SET method_type=?,config=?,enabled=?,verified=? WHERE id=?",
        params![
            settings.kind,
            settings.config.to_string(),
            settings.enabled,
            verified,
            id
        ],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM user_contact_methods WHERE id=?", [id])?;
    Ok(())
}

/// Stores a new code, which replaces an earlier one.
pub fn set_code(db: &Connection, id: i64, code_hash: &str, expires: &str) -> Result<()> {
    db.execute(
        "UPDATE user_contact_methods SET verified=false,verification_code_hash=?,verification_attempts=0,
        verification_expires_at=? WHERE id=?",
        params![code_hash, time_column(expires), id],
    )?;
    Ok(())
}

pub fn verification(db: &Connection, id: i64) -> Result<Verification> {
    db.query_row(
        "SELECT verified,coalesce(verification_expires_at>=?,false),verification_attempts,
        verification_code_hash FROM user_contact_methods WHERE id=?",
        params![time_column(&now()), id],
        |row| {
            Ok(Verification {
                verified: row.get(0)?,
                valid: row.get(1)?,
                attempts: row.get(2)?,
                code_hash: row.get(3)?,
            })
        },
    )
}

/// Counts an attempt at a code. Returns `false` when there were too many or the code is another one
/// by now.
pub fn count_attempt(db: &Connection, id: i64, code_hash: &str, most: i64) -> Result<bool> {
    let counted = db.execute(
        "UPDATE user_contact_methods SET verification_attempts=verification_attempts+1
        WHERE id=? AND verification_code_hash=? AND verification_attempts<?",
        params![id, code_hash, most],
    )?;
    Ok(counted == 1)
}

pub fn set_verified(db: &Connection, id: i64) -> Result<()> {
    db.execute(
        "UPDATE user_contact_methods SET verified=true,verification_code_hash='',
        verification_expires_at=NULL,verification_attempts=0 WHERE id=?",
        [id],
    )?;
    Ok(())
}
