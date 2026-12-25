//! The rules of a project: which clients they are for, and the settings those get.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use chrono::{SecondsFormat, Utc};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::{check, conditions::Conditions, heartbeat, lock, settings::Settings};
use crate::{
    Connection, Row,
    app::App,
    controllers::account::Project,
    db::peers::changed,
    error::{Error, Result, err, validation},
    middleware::{auth::Identity, extract::Body},
    time::{date, display_date},
};

const MAX_RULES: usize = 50;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Rule {
    pub id: i64,
    project_id: String,
    pub name: String,
    position: i64,
    pub enabled: bool,
    pub conditions: Value,
    pub settings: Value,
    created_by: Option<i64>,
    created_at: String,
    updated_at: String,
}

impl Rule {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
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

    /// The rules of a project in the order they apply, a later one over an earlier one.
    pub fn of(db: &Connection, project: &str) -> Result<Vec<Self>> {
        let rules = db
            .prepare(
                "SELECT id,project_id,name,position,enabled,conditions,
                    settings,created_by,created_at,updated_at
                FROM sdk_config_rules WHERE project_id=? ORDER BY position,id",
            )?
            .query_map([project], Self::read)?
            .collect::<rusqlite::Result<_>>()?;
        Ok(rules)
    }

    fn find(db: &Connection, project: &Project, id: i64) -> Result<Self> {
        let rules = Self::of(db, &project.id)?;
        rules
            .into_iter()
            .find(|rule| rule.id == id)
            .ok_or_else(missing)
    }
}

fn missing() -> Error {
    err(404, "Rule not found")
}

pub fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let db = app.read()?;
    check(&db, &project.id)?;
    Ok(Json(json!({
        "data": Rule::of(&db, &project.id)?,
        "heartbeatIntervalSeconds": heartbeat(),
    })))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Input {
    name: String,
    enabled: Option<bool>,
    conditions: Option<Value>,
    settings: Option<Value>,
    /// The `updatedAt` of the rule an update is based on.
    expected_updated_at: String,
}

/// A rule's fields as they are stored.
struct Checked {
    name: String,
    enabled: Option<bool>,
    conditions: String,
    settings: String,
}

impl Input {
    fn check(self) -> Result<Checked> {
        let name = self.name.trim();
        if name.is_empty() || name.chars().count() > 100 {
            return Err(validation(
                "name is required and must be at most 100 characters",
            ));
        }
        Ok(Checked {
            name: name.to_owned(),
            enabled: self.enabled,
            conditions: Conditions::parse(self.conditions)?,
            settings: Settings::parse(self.settings)?,
        })
    }
}

/// Microseconds, which PostgreSQL keeps whole: a client sends the time back to say what it changes.
fn timestamp() -> String {
    Utc::now().to_rfc3339_opts(SecondsFormat::Micros, true)
}

pub fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Input>,
) -> Result<(StatusCode, Json<Rule>)> {
    let input = input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check(&tx, &project.id)?;
    lock(&tx, &project)?;
    let rules = Rule::of(&tx, &project.id)?;
    if rules.len() >= MAX_RULES {
        return Err(validation("a project can have at most 50 rules"));
    }
    let position = rules.last().map_or(0, |rule| rule.position + 1);
    let at = timestamp();
    let id = tx.query_row(
        "INSERT INTO sdk_config_rules(project_id,name,position,enabled,conditions,settings,
            created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            project.id,
            input.name,
            position,
            input.enabled.unwrap_or(true),
            input.conditions,
            input.settings,
            user.id,
            at,
            at
        ],
        |row| row.get(0),
    )?;
    let rule = Rule::find(&tx, &project, id)?;
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(rule)))
}

pub fn update(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Input>,
) -> Result<Json<Rule>> {
    let expected = input.expected_updated_at.clone();
    let input = input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check(&tx, &project.id)?;
    lock(&tx, &project)?;
    let old = Rule::find(&tx, &project, id)?;
    if expected.is_empty() && user.kind != "session" {
        return Err(validation(
            "expectedUpdatedAt is required for agent updates; use updatedAt from the rule list",
        ));
    }
    if !expected.is_empty() {
        let expected = date(&expected)
            .map_err(|_| validation("expectedUpdatedAt must be an RFC3339 timestamp"))?;
        if expected != date(&old.updated_at)? {
            return Err(err(
                409,
                "Rule changed since it was read; list rules again and reapply the change",
            ));
        }
    }
    tx.execute(
        "UPDATE sdk_config_rules SET name=?,enabled=?,conditions=?,settings=?,updated_at=?
        WHERE id=? AND project_id=?",
        params![
            input.name,
            input.enabled.unwrap_or(old.enabled),
            input.conditions,
            input.settings,
            timestamp(),
            id,
            project.id
        ],
    )?;
    let rule = Rule::find(&tx, &project, id)?;
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(rule))
}

pub fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check(&tx, &project.id)?;
    lock(&tx, &project)?;
    let deleted = tx.execute(
        "DELETE FROM sdk_config_rules WHERE project_id=? AND id=?",
        params![project.id, id],
    )?;
    if deleted == 0 {
        return Err(missing());
    }
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(json!({})))
}

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Order {
    ids: Vec<i64>,
}

pub fn reorder(
    State(app): State<Arc<App>>,
    project: Project,
    Body(Order { ids }): Body<Order>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check(&tx, &project.id)?;
    lock(&tx, &project)?;
    let rules = Rule::of(&tx, &project.id)?;
    let known: HashSet<_> = rules.iter().map(|rule| rule.id).collect();
    if ids.len() != rules.len() || ids.iter().copied().collect::<HashSet<_>>() != known {
        return Err(validation(
            "ids must list every rule of the project exactly once",
        ));
    }
    for (position, id) in ids.into_iter().enumerate() {
        tx.execute(
            "UPDATE sdk_config_rules SET position=? WHERE project_id=? AND id=?",
            params![position as i64, project.id, id],
        )?;
    }
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(json!({})))
}
