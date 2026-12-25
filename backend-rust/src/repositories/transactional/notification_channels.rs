//! Notification channels: the services a project's rules can send to.

use rusqlite::{OptionalExtension, Result};
use serde_json::Value;

use crate::Connection;

/// The kind of a channel and the organization it belongs to.
pub fn owner(db: &Connection, id: i64) -> Result<Option<(String, Option<i64>)>> {
    db.query_row(
        "SELECT c.channel_type,p.organization_id FROM notification_channels c
        LEFT JOIN projects p ON p.id=c.project_id WHERE c.id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
    .optional()
}

/// The names and settings of the channels of an organization that open pages.
pub fn escalations(db: &Connection, org: i64) -> Result<Vec<(String, Value)>> {
    db.prepare(
        "SELECT c.name,c.config FROM notification_channels c JOIN projects p ON p.id=c.project_id
        WHERE p.organization_id=? AND c.channel_type='escalation' ORDER BY c.name,c.id",
    )?
    .query_map([org], |row| Ok((row.get(0)?, row.get(1)?)))?
    .collect()
}

/// The kind, settings and name of a channel that a page can go to.
pub fn page_target(db: &Connection, org: i64, id: i64) -> Result<Option<(String, Value, String)>> {
    db.query_row(
        "SELECT c.channel_type,c.config,c.name FROM notification_channels c
        JOIN projects p ON p.id=c.project_id
        WHERE p.organization_id=? AND c.id=? AND c.channel_type<>'escalation'",
        [org, id],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
    )
    .optional()
}
