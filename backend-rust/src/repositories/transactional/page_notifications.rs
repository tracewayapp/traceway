//! The delivery log of a page: whom it told, how, and what became of it.

use crate::{
    Connection, Row, db::dialect::time_column, models::oncall_page::Notification,
    time::display_date,
};
use rusqlite::{Result, params};

/// Marks the notifications of a page whose entries in the outbox, those with `cancel_key`, were
/// withdrawn.
pub fn cancel_withdrawn(db: &Connection, page: i64, cancel_key: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE page_notifications SET status='cancelled',sent_at=? WHERE page_id=?
        AND status='pending' AND id IN (SELECT page_notification_id FROM notification_outbox
        WHERE cancel_key=? AND status='cancelled')",
        params![time_column(at), page, cancel_key],
    )?;
    Ok(())
}

/// Records how sending went.
pub fn settle(db: &Connection, id: i64, status: &str, error: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE page_notifications SET status=?,error_msg=?,sent_at=? WHERE id=?",
        params![status, error, time_column(at), id],
    )?;
    Ok(())
}

fn read(row: &Row) -> Result<Notification> {
    let time = |time: Option<String>| time.map(display_date);
    Ok(Notification {
        id: row.get("id")?,
        page_id: row.get("page_id")?,
        level: row.get("level")?,
        iteration: row.get("iteration")?,
        user_id: row.get("user_id")?,
        target_desc: row.get("target_desc")?,
        method_type: row.get("method_type")?,
        status: row.get("status")?,
        error_msg: row.get("error_msg")?,
        scheduled_for: time(row.get("scheduled_for")?),
        created_at: display_date(row.get("created_at")?),
        sent_at: time(row.get("sent_at")?),
    })
}

/// The delivery log of a page.
pub fn list(db: &Connection, page: i64) -> Result<Vec<Notification>> {
    db.prepare("SELECT * FROM page_notifications WHERE page_id=? ORDER BY id")?
        .query_map([page], read)?
        .collect()
}

/// Whom a step of a page tells, and how.
pub struct NewNotification<'a> {
    pub page: i64,
    pub level: i64,
    pub iteration: i64,
    pub user: Option<i64>,
    pub target: &'a str,
    pub method: &'a str,
    pub scheduled_for: &'a str,
    /// Empty without a link of their own to acknowledge with.
    pub ack_token_hash: &'a str,
}

/// Stores an entry of the delivery log and returns its id.
pub fn insert(db: &Connection, new: &NewNotification, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO page_notifications(page_id,level,iteration,user_id,target_desc,method_type,
            scheduled_for,created_at,ack_token_hash)
        VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            new.page,
            new.level,
            new.iteration,
            new.user,
            new.target,
            new.method,
            time_column(new.scheduled_for),
            time_column(at),
            new.ack_token_hash
        ],
        |row| row.get(0),
    )
}
