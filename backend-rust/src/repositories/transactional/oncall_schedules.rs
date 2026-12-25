//! On-call schedules: who gets the pages of a team, and when.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row, db::dialect::time_column, models::oncall_schedule::Schedule,
    time::display_date,
};

fn read(row: &Row) -> Result<Schedule> {
    Ok(Schedule {
        id: row.get("id")?,
        organization_id: row.get("organization_id")?,
        team_id: row.get("team_id")?,
        name: row.get("name")?,
        description: row.get("description")?,
        timezone: row.get("timezone")?,
        definition: row.get("definition")?,
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

/// The schedules of an organization, or of one of its teams.
pub fn list(db: &Connection, org: i64, team: Option<i64>) -> Result<Vec<Schedule>> {
    db.prepare(
        "SELECT * FROM oncall_schedules WHERE organization_id=?1 AND (?2=0 OR team_id=?2)
        ORDER BY name,id",
    )?
    .query_map([org, team.unwrap_or_default()], read)?
    .collect()
}

pub fn find(db: &Connection, org: i64, id: i64) -> Result<Option<Schedule>> {
    db.query_row(
        "SELECT * FROM oncall_schedules WHERE organization_id=? AND id=?",
        [org, id],
        read,
    )
    .optional()
}

pub fn ids_of_team(db: &Connection, org: i64, team: i64) -> Result<Vec<i64>> {
    db.prepare("SELECT id FROM oncall_schedules WHERE team_id=? AND organization_id=?")?
        .query_map([team, org], |row| row.get(0))?
        .collect()
}

/// What an admin decides about a schedule.
pub struct Settings<'a> {
    pub team: i64,
    pub name: &'a str,
    pub description: &'a str,
    pub timezone: &'a str,
    /// The document as it is stored.
    pub definition: &'a str,
}

/// Stores a schedule and returns its id.
pub fn insert(db: &Connection, org: i64, settings: &Settings, user: i64, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO oncall_schedules(organization_id,team_id,name,description,timezone,definition,
            created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?8) RETURNING id",
        params![
            org,
            settings.team,
            settings.name,
            settings.description,
            settings.timezone,
            settings.definition,
            user,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, settings: &Settings, at: &str) -> Result<()> {
    db.execute(
        "UPDATE oncall_schedules SET team_id=?,name=?,description=?,timezone=?,definition=?,updated_at=?
        WHERE id=?",
        params![
            settings.team,
            settings.name,
            settings.description,
            settings.timezone,
            settings.definition,
            time_column(at),
            id
        ],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM oncall_schedules WHERE id=?", [id])?;
    Ok(())
}

/// The ids and definitions of the schedules of an organization.
pub fn definitions(db: &Connection, organization: i64) -> Result<Vec<(i64, Value)>> {
    db.prepare("SELECT id,definition FROM oncall_schedules WHERE organization_id=?")?
        .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect()
}

pub fn set_definition(db: &Connection, id: i64, definition: &Value, at: &str) -> Result<()> {
    db.execute(
        "UPDATE oncall_schedules SET definition=?,updated_at=? WHERE id=?",
        params![definition, time_column(at), id],
    )?;
    Ok(())
}
