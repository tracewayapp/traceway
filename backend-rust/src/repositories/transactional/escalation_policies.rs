//! Escalation policies: whom a page goes to, step by step, until somebody takes it.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row, db::dialect::time_column, models::escalation_policy::Policy,
    time::display_date,
};

fn read(row: &Row) -> Result<Policy> {
    Ok(Policy {
        id: row.get("id")?,
        organization_id: row.get("organization_id")?,
        name: row.get("name")?,
        definition: row.get("definition")?,
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

pub fn list(db: &Connection, org: i64) -> Result<Vec<Policy>> {
    db.prepare("SELECT * FROM escalation_policies WHERE organization_id=? ORDER BY name,id")?
        .query_map([org], read)?
        .collect()
}

pub fn find(db: &Connection, org: i64, id: i64) -> Result<Option<Policy>> {
    db.query_row(
        "SELECT * FROM escalation_policies WHERE organization_id=? AND id=?",
        [org, id],
        read,
    )
    .optional()
}

/// Whether a policy can page for a project.
pub fn belongs_to(db: &Connection, project: &str, policy: i64) -> Result<bool> {
    db.prepare(
        "SELECT 1 FROM escalation_policies e JOIN projects p ON p.organization_id=e.organization_id
        WHERE p.id=? AND e.id=?",
    )?
    .exists(params![project, policy])
}

/// The organization of a policy and its document.
pub fn definition(db: &Connection, id: i64) -> Result<Option<(i64, Value)>> {
    db.query_row(
        "SELECT organization_id,definition FROM escalation_policies WHERE id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
    .optional()
}

/// Stores a policy and returns its id.
pub fn insert(
    db: &Connection,
    org: i64,
    name: &str,
    definition: &str,
    user: i64,
    at: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO escalation_policies(organization_id,name,definition,created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?5) RETURNING id",
        params![org, name, definition, user, time_column(at)],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, name: &str, definition: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE escalation_policies SET name=?,definition=?,updated_at=? WHERE id=?",
        params![name, definition, time_column(at), id],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM escalation_policies WHERE id=?", [id])?;
    Ok(())
}
