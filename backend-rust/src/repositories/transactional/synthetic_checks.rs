//! Monitors: their settings and the state they are in.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row,
    db::dialect::{DELETE_LOCK, EDIT_LOCK, time_column},
    models::synthetic_check::{Check, Kind},
    time::display_date,
};

const BATCH: usize = 500;

pub(super) fn read(row: &Row) -> Result<Check> {
    let time = |column: &str| {
        row.get::<_, Option<String>>(column)
            .map(|time| time.map(display_date))
    };
    let kind: String = row.get("check_type")?;
    Ok(Check {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        name: row.get("name")?,
        check_type: Kind::parse(&kind).ok_or(rusqlite::Error::InvalidQuery)?,
        enabled: row.get("enabled")?,
        interval_seconds: row.get("interval_seconds")?,
        timeout_seconds: row.get("timeout_seconds")?,
        config: row.get("config")?,
        failure_threshold: row.get("failure_threshold")?,
        current_status: row.get("current_status")?,
        consecutive_failures: row.get("consecutive_failures")?,
        last_run_at: time("last_run_at")?,
        last_state_change_at: time("last_state_change_at")?,
        next_run_at: time("next_run_at")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

pub fn find(db: &Connection, project: &str, id: i64) -> Result<Option<Check>> {
    select(db, project, id, "")
}

/// Reads a monitor to change it. It is locked before its runs and pages everywhere, so that two
/// transactions never wait for each other.
pub fn lock(tx: &Connection, project: &str, id: i64) -> Result<Option<Check>> {
    select(tx, project, id, EDIT_LOCK)
}

/// `lock` before a deletion, which waits for new runs as well. The scheduler inserts a run and then
/// updates the monitor, so a deletion that let the insert through would wait for the scheduler while the
/// scheduler waits for it.
pub fn lock_to_delete(tx: &Connection, project: &str, id: i64) -> Result<Option<Check>> {
    select(tx, project, id, DELETE_LOCK)
}

fn select(db: &Connection, project: &str, id: i64, lock: &str) -> Result<Option<Check>> {
    db.query_row(
        &format!("SELECT * FROM synthetic_checks WHERE project_id=? AND id=?{lock}"),
        params![project, id],
        read,
    )
    .optional()
}

pub fn list(db: &Connection, project: &str) -> Result<Vec<Check>> {
    db.prepare("SELECT * FROM synthetic_checks WHERE project_id=? ORDER BY name,id")?
        .query_map([project], read)?
        .collect()
}

/// The monitors of an organization with these ids, in their order. Those that are gone are left out.
pub fn of_organization(
    db: &Connection,
    org: i64,
    ids: impl Iterator<Item = i64>,
) -> Result<Vec<Check>> {
    let mut find = db.prepare(
        "SELECT c.* FROM synthetic_checks c JOIN projects p ON p.id=c.project_id
        WHERE p.organization_id=? AND c.id=?",
    )?;
    let mut checks = vec![];
    for id in ids {
        checks.extend(find.query_row([org, id], read).optional()?);
    }
    Ok(checks)
}

/// Whether all of these are monitors of the organization.
pub fn belong_to(db: &Connection, org: i64, ids: &[i64]) -> Result<bool> {
    let mut own = db.prepare(
        "SELECT 1 FROM synthetic_checks c JOIN projects p ON p.id=c.project_id
        WHERE p.organization_id=? AND c.id=?",
    )?;
    for check in ids {
        if !own.exists([org, *check])? {
            return Ok(false);
        }
    }
    Ok(true)
}

/// The first of these checks that is not one of the project.
pub fn missing(db: &Connection, project: &str, ids: &[i64]) -> Result<Option<i64>> {
    let mut exists = db.prepare("SELECT 1 FROM synthetic_checks WHERE project_id=? AND id=?")?;
    for id in ids {
        if !exists.exists(params![project, id])? {
            return Ok(Some(*id));
        }
    }
    Ok(None)
}

/// The projects of an organization that have monitors, as ids and names.
pub fn projects(db: &Connection, org: i64) -> Result<Vec<(String, String)>> {
    db.prepare(
        "SELECT id,name FROM projects p WHERE organization_id=?
        AND EXISTS(SELECT 1 FROM synthetic_checks c WHERE c.project_id=p.id) ORDER BY name",
    )?
    .query_map([org], |row| Ok((row.get(0)?, row.get(1)?)))?
    .collect()
}

pub fn down(db: &Connection, project: &str) -> Result<i64> {
    db.query_row(
        "SELECT count(*) FROM synthetic_checks
        WHERE project_id=? AND enabled=true AND current_status='down'",
        [project],
        |row| row.get(0),
    )
}

pub fn down_in_organization(db: &Connection, org: i64) -> Result<i64> {
    db.query_row(
        "SELECT count(*) FROM synthetic_checks c JOIN projects p ON p.id=c.project_id
        WHERE p.organization_id=? AND c.enabled=true AND c.current_status='down'",
        [org],
        |row| row.get(0),
    )
}

/// What a person decides about a monitor.
pub struct Settings<'a> {
    pub name: &'a str,
    pub enabled: bool,
    pub interval_seconds: i64,
    pub timeout_seconds: i64,
    pub config: &'a Value,
    pub failure_threshold: i64,
}

/// Stores a monitor that is due at once and returns its id.
pub fn insert(
    db: &Connection,
    project: &str,
    kind: Kind,
    settings: &Settings,
    at: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO synthetic_checks(project_id,name,check_type,enabled,interval_seconds,timeout_seconds,
            config,failure_threshold,next_run_at,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?9,?9) RETURNING id",
        params![
            project,
            settings.name,
            kind.as_str(),
            settings.enabled,
            settings.interval_seconds,
            settings.timeout_seconds,
            settings.config,
            settings.failure_threshold,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, settings: &Settings, at: &str) -> Result<()> {
    db.execute(
        "UPDATE synthetic_checks SET name=?,enabled=?,interval_seconds=?,timeout_seconds=?,config=?,
        failure_threshold=?,updated_at=?7,next_run_at=?7 WHERE id=?8",
        params![
            settings.name,
            settings.enabled,
            settings.interval_seconds,
            settings.timeout_seconds,
            settings.config,
            settings.failure_threshold,
            time_column(at),
            id
        ],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM synthetic_checks WHERE id=?", [id])?;
    Ok(())
}

/// The monitors that have to run again.
pub fn due(tx: &Connection, at: &str) -> Result<Vec<Check>> {
    tx.prepare(&format!(
        "SELECT * FROM synthetic_checks WHERE enabled=true AND next_run_at<=?
        ORDER BY next_run_at LIMIT {BATCH}"
    ))?
    .query_map([time_column(at)], read)?
    .collect()
}

pub fn set_next_run(tx: &Connection, id: i64, at: &str) -> Result<()> {
    tx.execute(
        "UPDATE synthetic_checks SET next_run_at=? WHERE id=?",
        params![time_column(at), id],
    )?;
    Ok(())
}

/// Stores how a run at `at` went. `changed` is when the status did, if it did.
pub fn set_state(
    tx: &Connection,
    id: i64,
    at: &str,
    failures: i64,
    status: &str,
    changed: Option<&str>,
) -> Result<()> {
    tx.execute(
        "UPDATE synthetic_checks SET last_run_at=?,consecutive_failures=?,current_status=?,
            last_state_change_at=coalesce(?,last_state_change_at)
        WHERE id=?",
        params![
            time_column(at),
            failures,
            status,
            changed.map(time_column),
            id
        ],
    )?;
    Ok(())
}
