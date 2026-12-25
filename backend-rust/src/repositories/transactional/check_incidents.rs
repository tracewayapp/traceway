//! Incidents: outages that monitors found, and those that somebody recorded on a status page.

use chrono::{DateTime, Utc};
use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection, Row,
    models::check_incident::{CheckIncident, Entry, Incident},
    time::{display_date, stamp},
};

const OF_ORGANIZATION: &str = "FROM check_incidents i
    LEFT JOIN synthetic_checks c ON c.id=i.check_id
    LEFT JOIN projects p ON p.id=c.project_id
    LEFT JOIN status_pages s ON s.id=i.status_page_id
    WHERE coalesce(s.organization_id,p.organization_id)=?1";

fn read(row: &Row) -> Result<Incident> {
    Ok(Incident {
        id: row.get("id")?,
        check_id: row.get("check_id")?,
        project_id: row.get("project_id")?,
        status_page_id: row.get("status_page_id")?,
        title: row.get("title")?,
        started_at: display_date(row.get("started_at")?),
        resolved_at: row
            .get::<_, Option<String>>("resolved_at")?
            .map(display_date),
        error_message: row.get("error_message")?,
    })
}

pub fn find(db: &Connection, org: i64, id: i64) -> Result<Option<Incident>> {
    db.query_row(
        &format!("SELECT i.* {OF_ORGANIZATION} AND i.id=?2"),
        [org, id],
        read,
    )
    .optional()
}

/// The incidents of an organization from the newest one, or those that were not over at `since`.
pub fn all(db: &Connection, org: i64, since: Option<DateTime<Utc>>) -> Result<Vec<Entry>> {
    let since = since.unwrap_or(DateTime::UNIX_EPOCH);
    db.prepare(&format!(
        "SELECT i.*,c.name AS check_name,s.name AS status_page_name,
            (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id) AS updates_count,
            (SELECT m.id FROM post_mortems m WHERE m.incident_id=i.id) AS post_mortem_id
        {OF_ORGANIZATION} AND (i.started_at>=?2 OR i.resolved_at IS NULL OR i.resolved_at>=?2)
        ORDER BY i.started_at DESC,i.id DESC"
    ))?
    .query_map(params![org, stamp(since)], |row| {
        Ok(Entry {
            incident: read(row)?,
            check_name: row.get("check_name")?,
            status_page_name: row.get("status_page_name")?,
            updates_count: row.get("updates_count")?,
            post_mortem_id: row.get("post_mortem_id")?,
        })
    })?
    .collect()
}

/// The last incidents of a monitor.
pub fn of_check(db: &Connection, check: i64, limit: usize) -> Result<Vec<CheckIncident>> {
    db.prepare(&format!(
        "SELECT i.*,(SELECT p.id FROM post_mortems p WHERE p.incident_id=i.id) AS post_mortem_id,
            (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id) AS updates_count
        FROM check_incidents i WHERE check_id=? ORDER BY started_at DESC,id DESC LIMIT {limit}"
    ))?
    .query_map([check], |row| {
        Ok(CheckIncident {
            id: row.get("id")?,
            check_id: check,
            project_id: row.get("project_id")?,
            status_page_id: row.get("status_page_id")?,
            title: row.get("title")?,
            started_at: display_date(row.get("started_at")?),
            resolved_at: row
                .get::<_, Option<String>>("resolved_at")?
                .map(display_date),
            error_message: row.get("error_message")?,
            updates_count: row.get("updates_count")?,
            post_mortem_id: row.get("post_mortem_id")?,
        })
    })?
    .collect()
}

/// The project of an incident of an organization. One that somebody recorded has none.
pub fn project(db: &Connection, org: i64, id: i64) -> Result<Option<Option<String>>> {
    db.query_row(
        "SELECT i.project_id FROM check_incidents i
        LEFT JOIN synthetic_checks c ON c.id=i.check_id LEFT JOIN projects p ON p.id=c.project_id
        LEFT JOIN status_pages s ON s.id=i.status_page_id
        WHERE i.id=? AND (p.organization_id=? OR s.organization_id=?)",
        params![id, org, org],
        |row| row.get(0),
    )
    .optional()
}

/// The incident a monitor is in.
pub fn open(db: &Connection, check: i64) -> Result<Option<i64>> {
    db.query_row(
        "SELECT id FROM check_incidents WHERE check_id=? AND resolved_at IS NULL
        ORDER BY id DESC LIMIT 1",
        [check],
        |row| row.get(0),
    )
    .optional()
}

/// Stores an incident that a monitor found and returns its id.
pub fn insert_found(
    db: &Connection,
    project: &str,
    check: i64,
    at: &str,
    error: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO check_incidents(project_id,check_id,started_at,error_message)
        VALUES(?,?,?,?) RETURNING id",
        params![project, check, at, error],
        |row| row.get(0),
    )
}

/// Stores an incident that somebody recorded on a status page and returns its id.
pub fn insert_recorded(
    db: &Connection,
    page: i64,
    title: &str,
    start: DateTime<Utc>,
    end: Option<DateTime<Utc>>,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO check_incidents(status_page_id,title,started_at,resolved_at) VALUES(?,?,?,?)
        RETURNING id",
        params![page, title, stamp(start), end.map(stamp)],
        |row| row.get(0),
    )
}

pub fn resolve(db: &Connection, id: i64, at: &str) -> Result<()> {
    db.execute(
        "UPDATE check_incidents SET resolved_at=? WHERE id=?",
        params![at, id],
    )?;
    Ok(())
}

pub fn set_title(db: &Connection, id: i64, title: &str) -> Result<()> {
    db.execute(
        "UPDATE check_incidents SET title=? WHERE id=?",
        params![title, id],
    )?;
    Ok(())
}

pub fn set_times(
    db: &Connection,
    id: i64,
    start: DateTime<Utc>,
    end: Option<DateTime<Utc>>,
) -> Result<()> {
    db.execute(
        "UPDATE check_incidents SET started_at=?,resolved_at=? WHERE id=?",
        params![stamp(start), end.map(stamp), id],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM check_incidents WHERE id=?", [id])?;
    Ok(())
}
