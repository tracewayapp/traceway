//! Notification channels: the services a project's rules can send to.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row, db::dialect::config_column, models::notification_channel::NotificationChannel,
    time::display_date,
};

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
            at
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
            at,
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
