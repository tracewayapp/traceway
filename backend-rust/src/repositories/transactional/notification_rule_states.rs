//! What a rule remembers between two looks: whether it is firing, and what it has reported.
//!
//! A change applies only while the row is the one that was read, so of several servers that looked at a
//! rule one writes what it found, and what another reported meanwhile is not taken back.

use rusqlite::{OptionalExtension, Result, params};

use crate::{Connection, db::dialect::time_column, models::notification_rule::State};

pub fn find(db: &Connection, rule: i64) -> Result<Option<State>> {
    db.query_row(
        "SELECT id,firing,detail,updated_at FROM notification_rule_states WHERE rule_id=?",
        [rule],
        |row| {
            Ok(State {
                id: row.get(0)?,
                firing: row.get(1)?,
                detail: row.get(2)?,
                revision: row.get(3)?,
            })
        },
    )
    .optional()
}

/// Begins or ends the time a rule is firing. Returns whether it did.
pub fn set_firing(
    tx: &Connection,
    rule: i64,
    known: Option<&State>,
    firing: bool,
    at: &str,
) -> Result<bool> {
    let at = time_column(at);
    let since = firing.then_some(&at);
    let written = match known {
        Some(known) => tx.execute(
            "UPDATE notification_rule_states SET firing=?1,since=?2,updated_at=?3
            WHERE id=?4 AND firing<>?1 AND updated_at=?5",
            params![firing, since, at, known.id, known.revision],
        ),
        None => tx.execute(
            "INSERT INTO notification_rule_states(rule_id,firing,since,updated_at) VALUES(?,?,?,?)
            ON CONFLICT(rule_id) DO NOTHING",
            params![rule, firing, since, at],
        ),
    }?;
    Ok(written > 0)
}

/// Replaces what a rule noted about its reports. Returns whether it did.
pub fn set_detail(
    tx: &Connection,
    rule: i64,
    known: Option<&State>,
    detail: &str,
    at: &str,
) -> Result<bool> {
    let at = time_column(at);
    let written = match known {
        Some(known) => tx.execute(
            "UPDATE notification_rule_states SET detail=?,updated_at=?
            WHERE id=? AND detail=? AND updated_at=?",
            params![detail, at, known.id, known.detail, known.revision],
        ),
        None => tx.execute(
            "INSERT INTO notification_rule_states(rule_id,firing,updated_at,detail)
            VALUES(?,false,?,?) ON CONFLICT(rule_id) DO NOTHING",
            params![rule, at, detail],
        ),
    }?;
    Ok(written > 0)
}

pub fn clear(tx: &Connection, rule: i64) -> Result<()> {
    tx.execute(
        "DELETE FROM notification_rule_states WHERE rule_id=?",
        [rule],
    )?;
    Ok(())
}
