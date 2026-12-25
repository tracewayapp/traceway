//! The delivery log of a page: whom it told, how, and what became of it.

use rusqlite::{Result, params};

use crate::Connection;

/// Marks the notifications of a page whose entries in the outbox, those with `cancel_key`, were
/// withdrawn.
pub fn cancel_withdrawn(db: &Connection, page: i64, cancel_key: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE page_notifications SET status='cancelled',sent_at=? WHERE page_id=?
        AND status='pending' AND id IN (SELECT page_notification_id FROM notification_outbox
        WHERE cancel_key=? AND status='cancelled')",
        params![at, page, cancel_key],
    )?;
    Ok(())
}

/// Records how sending went.
pub fn settle(db: &Connection, id: i64, status: &str, error: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE page_notifications SET status=?,error_msg=?,sent_at=? WHERE id=?",
        params![status, error, at, id],
    )?;
    Ok(())
}
