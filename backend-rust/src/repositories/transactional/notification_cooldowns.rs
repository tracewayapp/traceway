//! When each rule last alerted, and about what. All servers share it, Go ones too, so that one of them
//! sends an alert that all of them find due.

use rusqlite::{OptionalExtension, Result, params};

use crate::{Connection, db::dialect::time_column};

/// Starts the cooldown of an alert, after those of the rule that began before `over` have ended. Returns
/// whether this call started it. The caller holds the rule.
pub fn claim(tx: &Connection, rule: i64, key: &str, over: &str, at: &str) -> Result<bool> {
    tx.execute(
        "DELETE FROM notification_rule_cooldowns WHERE rule_id=? AND last_fired_at<=?",
        params![rule, time_column(over)],
    )?;
    let started = tx.execute(
        "INSERT INTO notification_rule_cooldowns(rule_id,dedup_key,last_fired_at) VALUES(?,?,?)
        ON CONFLICT(rule_id,dedup_key) DO NOTHING",
        params![rule, key, time_column(at)],
    )?;
    Ok(started > 0)
}

/// When the alert was sent that started a cooldown.
pub fn started(db: &Connection, rule: i64, key: &str) -> Result<Option<String>> {
    db.query_row(
        "SELECT last_fired_at FROM notification_rule_cooldowns WHERE rule_id=? AND dedup_key=?",
        params![rule, key],
        |row| row.get(0),
    )
    .optional()
}

pub fn clear(tx: &Connection, rule: i64) -> Result<()> {
    tx.execute(
        "DELETE FROM notification_rule_cooldowns WHERE rule_id=?",
        [rule],
    )?;
    Ok(())
}
