//! Notification channels: the services a project's rules can send to.

use crate::{
    Connection, Row,
    db::dialect::{config_column, time_column},
    models::notification_channel::NotificationChannel,
    time::display_date,
};
use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

fn read(row: &Row) -> Result<NotificationChannel> {
    Ok(NotificationChannel {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        name: row.get("name")?,
        channel_type: row.get("channel_type")?,
        config: row.get("config")?,
        enabled: row.get("enabled")?,
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

pub fn find(db: &Connection, project: &str, id: i64) -> Result<Option<NotificationChannel>> {
    db.query_row(
        "SELECT * FROM notification_channels WHERE project_id=? AND id=?",
        params![project, id],
        read,
    )
    .optional()
}

pub fn exists(db: &Connection, project: &str, id: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM notification_channels WHERE project_id=? AND id=?")?
        .exists(params![project, id])
}

pub fn list(db: &Connection, project: &str) -> Result<Vec<NotificationChannel>> {
    db.prepare(
        "SELECT * FROM notification_channels WHERE project_id=? ORDER BY created_at DESC,id DESC",
    )?
    .query_map([project], read)?
    .collect()
}

/// What of a channel can be edited.
pub struct ChannelEdit<'a> {
    pub name: &'a str,
    pub channel_type: &'a str,
    pub config: &'a Value,
    pub enabled: bool,
}

/// Stores a channel and returns its id.
pub fn insert(
    db: &Connection,
    project: &str,
    edit: &ChannelEdit,
    created_by: i64,
    at: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO notification_channels(project_id,name,channel_type,config,enabled,created_by,
            created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?7) RETURNING id",
        params![
            project,
            edit.name,
            edit.channel_type,
            config_column(edit.config),
            edit.enabled,
            created_by,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, edit: &ChannelEdit, at: &str) -> Result<()> {
    db.execute(
        "UPDATE notification_channels SET name=?,channel_type=?,config=?,enabled=?,updated_at=? WHERE id=?",
        params![
            edit.name,
            edit.channel_type,
            config_column(edit.config),
            edit.enabled,
            time_column(at),
            id
        ],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, project: &str, id: i64) -> Result<()> {
    db.execute(
        "DELETE FROM notification_channels WHERE project_id=? AND id=?",
        params![project, id],
    )?;
    Ok(())
}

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
