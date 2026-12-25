//! The outbox: notifications that wait for a sender.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    db::dialect::{SKIP_LOCKED, time_column},
    models::outbox::Entry,
};

/// What a new entry consists of.
pub struct NewEntry<'a> {
    pub kind: &'a str,
    pub adapter: &'a str,
    pub config: &'a str,
    pub message: &'a str,
    pub due: &'a str,
    pub rule: Option<i64>,
    pub project: Option<&'a str>,
    pub channel: &'a str,
    /// What `withdraw` and `queued_since` find it by.
    pub cancel_key: &'a str,
    pub page_notification: Option<i64>,
}

/// Stores an entry and returns its id.
pub fn insert(db: &Connection, new: &NewEntry, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,
            rule_id,project_id,channel_name,cancel_key,page_notification_id,created_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            new.kind,
            new.adapter,
            new.config,
            new.message,
            time_column(new.due),
            new.rule,
            new.project,
            new.channel,
            new.cancel_key,
            new.page_notification,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

/// Withdraws what has not been sent.
pub fn withdraw(db: &Connection, cancel_key: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE notification_outbox SET status='cancelled',sent_at=?
        WHERE cancel_key=? AND status IN ('pending','sending')",
        params![time_column(at), cancel_key],
    )?;
    Ok(())
}

/// Whether an entry with this key was queued after `after`, and since the rule was last changed.
pub fn queued_since(db: &Connection, cancel_key: &str, rule: i64, after: &str) -> Result<bool> {
    db.query_row(
        "SELECT EXISTS(SELECT 1 FROM notification_outbox WHERE cancel_key=? AND created_at>?
            AND created_at>(SELECT updated_at FROM notification_rules WHERE id=?))",
        params![cancel_key, time_column(after), rule],
        |row| row.get(0),
    )
}

/// Takes the next entry that is due, or that another sender claimed before `lost` and never
/// reported back about.
pub fn claim(db: &Connection, claimed_at: &str, lost: &str) -> Result<Option<Entry>> {
    let due =
        "((status='pending' AND next_attempt_at<=?1) OR (status='sending' AND claimed_at<?2))";
    let sql = format!(
        "UPDATE notification_outbox SET status='sending',claimed_at=?1,attempts=attempts+1
        WHERE id=(SELECT id FROM notification_outbox WHERE {due}
            ORDER BY CASE WHEN kind='page' THEN 0 ELSE 1 END,next_attempt_at,id LIMIT 1{SKIP_LOCKED})
        AND {due}
        RETURNING id,adapter_type,adapter_config,message,attempts,project_id,rule_id,channel_name,
            page_notification_id"
    );
    db.query_row(
        &sql,
        params![time_column(claimed_at), time_column(lost)],
        |row| {
            Ok(Entry {
                id: row.get(0)?,
                claimed_at: claimed_at.to_owned(),
                adapter: row.get(1)?,
                config: row.get(2)?,
                message: row.get(3)?,
                attempt: row.get(4)?,
                project: row.get(5)?,
                rule: row.get(6)?,
                channel: row.get(7)?,
                page_notification: row.get(8)?,
            })
        },
    )
    .optional()
}

/// How sending an entry went.
pub struct Outcome<'a> {
    pub status: &'a str,
    /// When to try again.
    pub next: &'a str,
    pub error: &'a str,
    /// When it was done with, unless it is tried again.
    pub sent_at: Option<&'a str>,
}

/// Returns whether this sender still held the entry.
pub fn settle(db: &Connection, entry: &Entry, outcome: &Outcome) -> Result<bool> {
    let held = db.execute(
        "UPDATE notification_outbox SET status=?,next_attempt_at=?,last_error=?,sent_at=?,claimed_at=NULL
        WHERE id=? AND claimed_at=? AND status='sending'",
        params![
            outcome.status,
            time_column(outcome.next),
            outcome.error,
            outcome.sent_at.map(time_column),
            entry.id,
            time_column(&entry.claimed_at)
        ],
    )?;
    Ok(held == 1)
}

/// The rule and the time of every alert that is still in the outbox.
pub fn alerts(db: &Connection) -> Result<Vec<(i64, String)>> {
    db.prepare(
        "SELECT rule_id,created_at FROM notification_outbox
        WHERE rule_id IS NOT NULL AND kind='rule'",
    )?
    .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
    .collect()
}

/// Deletes what was settled, or failed, before a time, and tells how much that was.
pub fn prune(db: &Connection, settled_before: &str, failed_before: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM notification_outbox
        WHERE (status IN ('sent','cancelled') AND created_at < ?)
            OR (status='failed' AND created_at < ?)",
        params![time_column(settled_before), time_column(failed_before)],
    )
}
