//! What the public reads about the course of an incident.

use rusqlite::{Result, params};

use crate::{
    Connection, Row, db::dialect::time_column, models::incident_update::IncidentUpdate,
    time::display_date,
};

fn read(row: &Row) -> Result<IncidentUpdate> {
    Ok(IncidentUpdate {
        id: row.get("id")?,
        incident_id: row.get("incident_id")?,
        status: row.get("status")?,
        message: row.get("message")?,
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
    })
}

/// The updates of an incident from the newest one.
pub fn list(db: &Connection, incident: i64) -> Result<Vec<IncidentUpdate>> {
    db.prepare(
        "SELECT * FROM incident_updates WHERE incident_id=? ORDER BY created_at DESC,id DESC",
    )?
    .query_map([incident], read)?
    .collect()
}

/// Stores what somebody wrote about an incident.
pub fn insert(
    db: &Connection,
    incident: i64,
    user: i64,
    (status, message): (&str, &str),
    at: &str,
) -> Result<IncidentUpdate> {
    db.query_row(
        "INSERT INTO incident_updates(incident_id,status,message,created_by,created_at)
        VALUES(?,?,?,?,?) RETURNING *",
        params![incident, status, message, user, time_column(at)],
        read,
    )
}

/// Stores what a monitor found.
pub fn insert_found(db: &Connection, incident: i64, status: &str, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO incident_updates(incident_id,status,created_at) VALUES(?,?,?)",
        params![incident, status, time_column(at)],
    )?;
    Ok(())
}

/// Returns whether there was one.
pub fn delete(db: &Connection, incident: i64, id: i64) -> Result<bool> {
    let deleted = db.execute(
        "DELETE FROM incident_updates WHERE id=? AND incident_id=?",
        [id, incident],
    )?;
    Ok(deleted > 0)
}
