//! The chains by which people are paged: which contact method, and how long after the page.

use rusqlite::{Result, params};

use crate::{Connection, db::dialect::time_column, models::contact_method::ChainStep};

/// The steps for pages of an urgency, `high` or `low`.
pub fn chain(db: &Connection, user: i64, urgency: &str) -> Result<Vec<ChainStep>> {
    db.prepare(
        "SELECT id,contact_method_id,delay_minutes FROM user_notification_rules
        WHERE user_id=? AND urgency=? ORDER BY position",
    )?
    .query_map(params![user, urgency], |row| {
        Ok(ChainStep {
            id: row.get(0)?,
            contact_method_id: row.get(1)?,
            delay_minutes: row.get(2)?,
        })
    })?
    .collect()
}

/// A step of the chain for pages of an urgency.
pub struct NewStep<'a> {
    pub urgency: &'a str,
    pub position: usize,
    pub delay_minutes: i64,
    pub contact_method: i64,
}

pub fn insert(db: &Connection, user: i64, step: &NewStep, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO user_notification_rules(user_id,urgency,position,delay_minutes,
            contact_method_id,created_at) VALUES(?,?,?,?,?,?)",
        params![
            user,
            step.urgency,
            step.position,
            step.delay_minutes,
            step.contact_method,
            time_column(at)
        ],
    )?;
    Ok(())
}

/// Removes both chains of a user.
pub fn clear(db: &Connection, user: i64) -> Result<()> {
    db.execute(
        "DELETE FROM user_notification_rules WHERE user_id=?",
        [user],
    )?;
    Ok(())
}
