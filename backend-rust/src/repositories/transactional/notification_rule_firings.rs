//! The alerts a rule has open, one for each series it watches.

use rusqlite::params;

use crate::{
    Connection,
    db::dialect::time_column,
    error::Result,
    models::notification_rule::Firing,
    time::{date, display_date},
};

pub fn list(db: &Connection, rule: i64) -> Result<Vec<Firing>> {
    type Row = (String, String, Option<String>);
    let rows = db
        .prepare(
            "SELECT token,coalesce(last_notified_at,since),silent_since
            FROM notification_rule_firing WHERE rule_id=? ORDER BY token",
        )?
        .query_map([rule], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
        .collect::<rusqlite::Result<Vec<Row>>>()?;
    let time = |text| date(&display_date(text));
    rows.into_iter()
        .map(|(token, notified_at, silent_since)| {
            Ok(Firing {
                token,
                notified_at: time(notified_at)?,
                silent_since: silent_since.map(time).transpose()?,
            })
        })
        .collect()
}

pub fn tokens(db: &Connection, rule: i64) -> rusqlite::Result<Vec<String>> {
    db.prepare("SELECT token FROM notification_rule_firing WHERE rule_id=?")?
        .query_map([rule], |row| row.get(0))?
        .collect()
}

/// Opens the alert about `token`, or notes that it was told about again.
pub fn open(
    db: &Connection,
    rule: i64,
    token: &str,
    page_key: &str,
    at: &str,
) -> rusqlite::Result<()> {
    db.execute(
        "INSERT INTO notification_rule_firing(rule_id,token,page_key,since,last_notified_at)
        VALUES(?1,?2,?3,?4,?4) ON CONFLICT(rule_id,page_key)
        DO UPDATE SET last_notified_at=excluded.last_notified_at,silent_since=NULL",
        params![rule, token, page_key, time_column(at)],
    )?;
    Ok(())
}

/// Returns whether it was still open.
pub fn close(db: &Connection, rule: i64, token: &str) -> rusqlite::Result<bool> {
    let removed = db.execute(
        "DELETE FROM notification_rule_firing WHERE rule_id=? AND token=?",
        params![rule, token],
    )?;
    Ok(removed > 0)
}

pub fn clear(db: &Connection, rule: i64) -> rusqlite::Result<()> {
    db.execute(
        "DELETE FROM notification_rule_firing WHERE rule_id=?",
        [rule],
    )?;
    Ok(())
}

/// Notes since when the series has sent nothing, or that it does again.
pub fn set_silent(
    db: &Connection,
    rule: i64,
    token: &str,
    since: Option<&str>,
) -> rusqlite::Result<()> {
    db.execute(
        "UPDATE notification_rule_firing SET silent_since=? WHERE rule_id=? AND token=?",
        params![since.map(time_column), rule, token],
    )?;
    Ok(())
}
