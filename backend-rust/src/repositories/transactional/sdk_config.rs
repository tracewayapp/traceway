//! What SDKs are told to record: the rules of a project, and its captures.

use chrono::Utc;
use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row,
    db::dialect::time_column,
    models::sdk_config::{Capture, NewCapture, Rule, RuleFields, Stage},
    time::{date, display_date, now},
};

/// The rules of a project in the order they apply, a later one over an earlier one.
pub fn rules(db: &Connection, project: &str) -> Result<Vec<Rule>> {
    db.prepare(
        "SELECT id,project_id,name,position,enabled,conditions,
                    settings,created_by,created_at,updated_at
                FROM sdk_config_rules WHERE project_id=? ORDER BY position,id",
    )?
    .query_map([project], read_rule)?
    .collect()
}

fn read_rule(row: &Row) -> Result<Rule> {
    Ok(Rule {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        name: row.get("name")?,
        position: row.get("position")?,
        enabled: row.get("enabled")?,
        conditions: row.get("conditions")?,
        settings: row.get("settings")?,
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

/// What a rule tells SDKs to record.
pub fn settings(db: &Connection, project: &str, rule: i64) -> Result<Option<Value>> {
    db.query_row(
        "SELECT settings FROM sdk_config_rules WHERE project_id=? AND id=?",
        params![project, rule],
        |row| row.get(0),
    )
    .optional()
}

/// Stores a rule and returns its id.
pub fn insert_rule(
    db: &Connection,
    project: &str,
    rule: &RuleFields,
    position: i64,
    user: i64,
    at: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO sdk_config_rules(project_id,name,position,enabled,conditions,settings,
            created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            project,
            rule.name,
            position,
            rule.enabled,
            rule.conditions,
            rule.settings,
            user,
            time_column(at),
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update_rule(
    db: &Connection,
    project: &str,
    id: i64,
    rule: &RuleFields,
    at: &str,
) -> Result<()> {
    db.execute(
        "UPDATE sdk_config_rules SET name=?,enabled=?,conditions=?,settings=?,updated_at=?
        WHERE id=? AND project_id=?",
        params![
            rule.name,
            rule.enabled,
            rule.conditions,
            rule.settings,
            time_column(at),
            id,
            project
        ],
    )?;
    Ok(())
}

/// Deletes a rule and returns whether there was one.
pub fn delete_rule(db: &Connection, project: &str, id: i64) -> Result<bool> {
    let deleted = db.execute(
        "DELETE FROM sdk_config_rules WHERE project_id=? AND id=?",
        params![project, id],
    )?;
    Ok(deleted > 0)
}

pub fn place_rule(db: &Connection, project: &str, id: i64, position: i64) -> Result<()> {
    db.execute(
        "UPDATE sdk_config_rules SET position=? WHERE project_id=? AND id=?",
        params![position, project, id],
    )?;
    Ok(())
}

/// The active captures of a project, then the latest others.
pub fn captures(db: &Connection, project: &str) -> Result<Vec<Capture>> {
    db.prepare(
        "SELECT id,project_id,label,
                    conditions,actions,expires_at,cancelled_at,created_by,created_at,delivered_at,
                    applied_at,received_at
                FROM sdk_captures WHERE project_id=?
                ORDER BY CASE WHEN cancelled_at IS NULL AND expires_at>? THEN 0 ELSE 1 END,
                    created_at DESC
                LIMIT 50",
    )?
    .query_map(params![project, time_column(&now())], read_capture)?
    .collect()
}

fn read_capture(row: &Row) -> Result<Capture> {
    let time = |column| {
        let time: Result<Option<String>> = row.get(column);
        time.map(|time| time.map(display_date))
    };
    let expires_at = display_date(row.get("expires_at")?);
    let cancelled_at = time("cancelled_at")?;
    let mut capture = Capture {
        delivered_at: time("delivered_at")?,
        applied_at: time("applied_at")?,
        received_at: time("received_at")?,
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        label: row.get("label")?,
        conditions: row.get("conditions")?,
        actions: row.get("actions")?,
        active: cancelled_at.is_none() && date(&expires_at).is_ok_and(|end| end > Utc::now()),
        expires_at,
        cancelled_at,
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
        status: "",
    };
    capture.status = capture.status();
    Ok(capture)
}

pub fn insert_capture(db: &Connection, capture: &NewCapture) -> Result<()> {
    db.execute(
        "INSERT INTO sdk_captures(id,project_id,label,conditions,actions,expires_at,created_by,
            created_at)
        VALUES(?,?,?,?,?,?,?,?)",
        params![
            capture.id,
            capture.project,
            capture.label,
            capture.conditions,
            capture.actions,
            time_column(capture.expires_at),
            capture.created_by,
            time_column(&now())
        ],
    )?;
    Ok(())
}

pub fn cancel_capture(db: &Connection, project: &str, id: &str) -> Result<()> {
    db.execute(
        "UPDATE sdk_captures SET cancelled_at=?
        WHERE project_id=? AND id=? AND cancelled_at IS NULL",
        params![time_column(&now()), project, id],
    )?;
    Ok(())
}

/// Notes when a capture first got to a stage.
pub fn mark_capture(
    db: &Connection,
    project: &str,
    id: &str,
    stage: Stage,
    at: &str,
) -> Result<()> {
    let col = match stage {
        Stage::Received => "received_at",
        Stage::Delivered => "delivered_at",
        Stage::Applied => "applied_at",
    };
    db.execute(
        &format!("UPDATE sdk_captures SET {col}=? WHERE project_id=? AND id=? AND {col} IS NULL"),
        params![time_column(at), project, id],
    )?;
    Ok(())
}
