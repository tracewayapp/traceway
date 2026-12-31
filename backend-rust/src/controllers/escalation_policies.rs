//! Escalation policies: whom a page goes to, step by step, until somebody takes it.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, put},
};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, err, internal, validation},
    json::{canonical, object_or_default},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        escalation_policy::{Definition, Policy},
        project::Project,
    },
    oncall::{Named, SCHEMA_VERSION},
    repositories::transactional::{escalation_policies, notification_channels, organizations},
    time::now,
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Admin, Member, Project};
    Router::new()
        .route(
            "/api/escalation-policies",
            get(allow(Project, of_project).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/escalation-policies",
            get(allow(Member, list).agents_read()).post(allow(Admin, create).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/escalation-policies/{id}",
            put(allow(Admin, update).agents_write()).delete(allow(Admin, delete).agents_write()),
        )
}

fn find(db: &Connection, org: i64, id: i64) -> Result<Policy> {
    escalation_policies::find(db, org, id)?.ok_or_else(|| err(404, "Escalation policy not found"))
}

#[derive(Deserialize)]
struct Edit {
    #[serde(default)]
    name: String,
    #[serde(default)]
    definition: Value,
}

impl Edit {
    /// Returns the name and the document to store.
    fn checked(&self, db: &Connection, org: i64, id: Option<i64>) -> Result<(&str, String)> {
        let name = self.name.trim();
        Named::Policy.check(db, org, id, name)?;
        let mut definition: Definition = object_or_default(&self.definition)
            .map_err(|_| validation("The escalation policy definition is not valid JSON."))?;
        definition.check(db, org)?;
        definition.schema_version = SCHEMA_VERSION;
        Ok((name, canonical(&definition).map_err(internal)?))
    }
}

fn of_project(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let policies = escalation_policies::list(&*app.read()?, project.org)?;
    Ok(Json(json!({"policies": policies})))
}

fn list(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let policies = escalation_policies::list(&*app.read()?, org)?;
    Ok(Json(json!({"policies": policies})))
}

fn create(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(org): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<Policy>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    let (name, definition) = input.checked(&tx, org, None)?;
    let id = escalation_policies::insert(&tx, org, name, &definition, user.id, &now())?;
    let policy = find(&tx, org, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(policy)))
}

fn update(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Edit>,
) -> Result<Json<Policy>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    let (name, definition) = input.checked(&tx, org, Some(id))?;
    escalation_policies::update(&tx, id, name, &definition, &now())?;
    let policy = find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(policy))
}

fn delete(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    let channels = notification_channels::escalations(&tx, org)?;
    let users: Vec<_> = channels
        .into_iter()
        .filter(|(_, config)| config["policyId"] == id)
        .map(|(name, _)| name)
        .collect();
    if !users.is_empty() {
        return Err(validation(&format!(
            "This policy is used by notification channel(s): {}. Remove those channels first.",
            users.join(", ")
        )));
    }
    escalation_policies::delete(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Escalation policy deleted"})))
}
