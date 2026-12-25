//! The rules of a project: which clients they are for, and the settings those get.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use chrono::{SecondsFormat, Utc};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    db::peers::changed,
    error::{Error, Result, err, validation},
    middleware::{auth::Identity, extract::Body},
    models::{
        project::Project,
        sdk_config::{Rule, RuleFields},
    },
    repositories::transactional::{projects, sdk_config},
    sdk::{check, conditions::Conditions, heartbeat, settings::Settings},
    time::date,
};

const MAX_RULES: usize = 50;

fn find(db: &Connection, project: &Project, id: i64) -> Result<Rule> {
    let rules = sdk_config::rules(db, &project.id)?;
    rules
        .into_iter()
        .find(|rule| rule.id == id)
        .ok_or_else(missing)
}

fn missing() -> Error {
    err(404, "Rule not found")
}

pub fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let db = app.read()?;
    check(&db, &project.id)?;
    Ok(Json(json!({
        "data": sdk_config::rules(&db, &project.id)?,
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

impl Checked {
    fn fields(&self, enabled: bool) -> RuleFields<'_> {
        RuleFields {
            name: &self.name,
            enabled,
            conditions: &self.conditions,
            settings: &self.settings,
        }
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
    projects::lock(&tx, &project.id)?;
    let rules = sdk_config::rules(&tx, &project.id)?;
    if rules.len() >= MAX_RULES {
        return Err(validation("a project can have at most 50 rules"));
    }
    let position = rules.last().map_or(0, |rule| rule.position + 1);
    let at = timestamp();
    let fields = input.fields(input.enabled.unwrap_or(true));
    let id = sdk_config::insert_rule(&tx, &project.id, &fields, position, user.id, &at)?;
    let rule = find(&tx, &project, id)?;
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
    projects::lock(&tx, &project.id)?;
    let old = find(&tx, &project, id)?;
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
    let fields = input.fields(input.enabled.unwrap_or(old.enabled));
    sdk_config::update_rule(&tx, &project.id, id, &fields, &timestamp())?;
    let rule = find(&tx, &project, id)?;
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
    projects::lock(&tx, &project.id)?;
    if !sdk_config::delete_rule(&tx, &project.id, id)? {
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
    projects::lock(&tx, &project.id)?;
    let rules = sdk_config::rules(&tx, &project.id)?;
    let known: HashSet<_> = rules.iter().map(|rule| rule.id).collect();
    if ids.len() != rules.len() || ids.iter().copied().collect::<HashSet<_>>() != known {
        return Err(validation(
            "ids must list every rule of the project exactly once",
        ));
    }
    for (position, id) in ids.into_iter().enumerate() {
        sdk_config::place_rule(&tx, &project.id, id, position as i64)?;
    }
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(json!({})))
}
