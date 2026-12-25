//! What a rule remembers between two looks: whether it is firing, and what it has reported.

use rusqlite::{OptionalExtension, Result, params};

use crate::{Connection, db::dialect::time_column};

/// Returns whether this is a change.
pub fn set_firing(tx: &Connection, rule: i64, firing: bool, at: &str) -> Result<bool> {
    let changed = if firing {
        tx.execute(
            "INSERT INTO notification_rule_states(rule_id,firing,since,updated_at) VALUES(?1,true,?2,?2)
            ON CONFLICT(rule_id) DO UPDATE SET firing=true,since=excluded.since,updated_at=excluded.updated_at
            WHERE notification_rule_states.firing=false",
            params![rule, time_column(at)],
        )?
    } else {
        tx.execute(
            "UPDATE notification_rule_states SET firing=false,since=NULL,updated_at=?
            WHERE rule_id=? AND firing=true",
            params![time_column(at), rule],
        )?
    };
    Ok(changed > 0)
}

/// What the rule noted about its reports.
pub fn detail(db: &Connection, rule: i64) -> Result<Option<String>> {
    db.query_row(
        "SELECT detail FROM notification_rule_states WHERE rule_id=?",
        [rule],
        |row| row.get(0),
    )
    .optional()
}

/// Replaces the detail unless it is no longer `before`. Returns whether it did.
pub fn replace_detail(
    db: &Connection,
    rule: i64,
    before: &str,
    detail: &str,
    at: &str,
) -> Result<bool> {
    let written = db.execute(
        "UPDATE notification_rule_states SET detail=?,updated_at=? WHERE rule_id=? AND detail=?",
        params![detail, time_column(at), rule, before],
    )?;
    Ok(written > 0)
}

/// Stores the first detail of a rule. Returns whether nobody else had.
pub fn insert_detail(db: &Connection, rule: i64, detail: &str, at: &str) -> Result<bool> {
    let written = db.execute(
        "INSERT INTO notification_rule_states(rule_id,firing,updated_at,detail)
        VALUES(?,false,?,?) ON CONFLICT(rule_id) DO NOTHING",
        params![rule, time_column(at), detail],
    )?;
    Ok(written > 0)
}
