//! Escalation policies: whom a page goes to, step by step, until somebody takes it.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, put},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::oncall::{Named, is_member};
use crate::{
    Connection, Row,
    app::App,
    controllers::account::Project,
    error::{Result, err, internal, validation},
    json::{canonical, object, object_or_default, or_default},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    time::{display_date, now},
};

const SCHEMA_VERSION: i64 = 1;
const MAX_STEPS: usize = 10;
const MAX_TARGETS: usize = 10;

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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Policy {
    id: i64,
    organization_id: i64,
    name: String,
    definition: Value,
    created_by: Option<i64>,
    created_at: String,
    updated_at: String,
}

impl Policy {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            organization_id: row.get("organization_id")?,
            name: row.get("name")?,
            definition: row.get("definition")?,
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    fn all(db: &Connection, org: i64) -> Result<Vec<Self>> {
        Ok(db
            .prepare("SELECT * FROM escalation_policies WHERE organization_id=? ORDER BY name,id")?
            .query_map([org], Self::read)?
            .collect::<rusqlite::Result<_>>()?)
    }

    fn find(db: &Connection, org: i64, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM escalation_policies WHERE organization_id=? AND id=?",
            [org, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Escalation policy not found"))
    }
}

/// Whether a policy can page for a project.
pub fn belongs_to(db: &Connection, project: &str, policy: i64) -> Result<bool> {
    Ok(db
        .prepare(
            "SELECT 1 FROM escalation_policies e JOIN projects p ON p.organization_id=e.organization_id
            WHERE p.id=? AND e.id=?",
        )?
        .exists(params![project, policy])?)
}

/// The document a policy is stored as.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Definition {
    schema_version: i64,
    #[serde(deserialize_with = "or_default")]
    pub steps: Vec<Step>,
    /// How often the steps start over when nobody took the page.
    pub repeat_count: i64,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub urgency: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Step {
    #[serde(deserialize_with = "or_default")]
    pub targets: Vec<Target>,
    pub delay_minutes: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Target {
    #[serde(rename = "type")]
    pub kind: String,
    pub id: i64,
}

impl Definition {
    fn check(&self, db: &Connection, org: i64) -> Result<()> {
        let version = self.schema_version;
        if !matches!(version, 0 | SCHEMA_VERSION) {
            return Err(validation(&format!(
                "Unsupported escalation policy schemaVersion {version}, this server supports schemaVersion {SCHEMA_VERSION}."
            )));
        }
        if self.steps.is_empty() {
            return Err(validation("An escalation policy needs at least one step."));
        }
        if self.steps.len() > MAX_STEPS {
            return Err(validation(
                "An escalation policy can have at most 10 steps.",
            ));
        }
        if !(0..=5).contains(&self.repeat_count) {
            return Err(validation("The repeat count must be between 0 and 5."));
        }
        if !matches!(self.urgency.as_str(), "" | "auto" | "high" | "low") {
            return Err(validation("The urgency must be auto, high, or low."));
        }
        for (step, number) in self.steps.iter().zip(1..) {
            let problem = |what: &str| validation(&format!("Step {number} {what}"));
            if step.targets.is_empty() {
                return Err(problem("needs at least one target."));
            }
            if step.targets.len() > MAX_TARGETS {
                return Err(problem("can have at most 10 targets."));
            }
            if !(1..=1440).contains(&step.delay_minutes) {
                return Err(problem("needs a delay between 1 and 1440 minutes."));
            }
            for target in &step.targets {
                if let Some(what) = target.problem(db, org)? {
                    return Err(problem(&what));
                }
            }
        }
        Ok(())
    }

    /// Whether a step goes to one of these teams, schedules or whatever `kind` is.
    fn targets(&self, kind: &str, ids: &[i64]) -> bool {
        let mut targets = self.steps.iter().flat_map(|step| &step.targets);
        targets.any(|target| target.kind == kind && ids.contains(&target.id))
    }
}

impl Target {
    /// What is wrong with it, after "Step 2 ".
    fn problem(&self, db: &Connection, org: i64) -> Result<Option<String>> {
        let owned = |table: &str| -> Result<bool> {
            let sql = format!("SELECT 1 FROM {table} WHERE organization_id=? AND id=?");
            Ok(db.prepare(&sql)?.exists([org, self.id])?)
        };
        let (found, problem) = match self.kind.as_str() {
            "schedule" => (
                owned("oncall_schedules")?,
                "references a schedule that does not exist in this organization.",
            ),
            "team" => (
                owned("teams")?,
                "references a team that does not exist in this organization.",
            ),
            "user" => (
                is_member(db, org, self.id)?,
                "references a user who is not a member of this organization.",
            ),
            "channel" => {
                let channel: Option<(String, Option<i64>)> = db
                    .query_row(
                        "SELECT c.channel_type,p.organization_id FROM notification_channels c
                        LEFT JOIN projects p ON p.id=c.project_id WHERE c.id=?",
                        [self.id],
                        |row| Ok((row.get(0)?, row.get(1)?)),
                    )
                    .optional()?;
                match channel {
                    None => (
                        false,
                        "references a notification channel that does not exist.",
                    ),
                    // It would open a page for a page.
                    Some((kind, _)) if kind == "escalation" => {
                        (false, "cannot target an escalation channel.")
                    }
                    Some((_, owner)) => (
                        owner == Some(org),
                        "references a notification channel outside this organization.",
                    ),
                }
            }
            kind => return Ok(Some(format!("has an unknown target type {kind:?}."))),
        };
        Ok((!found).then(|| problem.into()))
    }
}

/// Refuses to remove teams or schedules that a policy still pages.
pub fn check_unused(
    db: &Connection,
    org: i64,
    kind: &str,
    ids: &[i64],
    reason: &str,
) -> Result<()> {
    let mut users = vec![];
    for policy in Policy::all(db, org)? {
        // A definition that cannot be read may refer to anything.
        let used = object::<Definition>(&policy.definition)
            .map_or(true, |definition| definition.targets(kind, ids));
        if used && !ids.is_empty() {
            users.push(policy.name);
        }
    }
    if users.is_empty() {
        return Ok(());
    }
    Err(validation(&format!(
        "{reason} escalation policy(ies): {}. Remove those steps first.",
        users.join(", ")
    )))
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
    let policies = Policy::all(&*app.read()?, project.org)?;
    Ok(Json(json!({"policies": policies})))
}

fn list(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let policies = Policy::all(&*app.read()?, org)?;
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
    let (name, definition) = input.checked(&tx, org, None)?;
    let id = tx.query_row(
        "INSERT INTO escalation_policies(organization_id,name,definition,created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?5) RETURNING id",
        params![org, name, definition, user.id, now()],
        |row| row.get(0),
    )?;
    let policy = Policy::find(&tx, org, id)?;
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
    Policy::find(&tx, org, id)?;
    let (name, definition) = input.checked(&tx, org, Some(id))?;
    tx.execute(
        "UPDATE escalation_policies SET name=?,definition=?,updated_at=? WHERE id=?",
        params![name, definition, now(), id],
    )?;
    let policy = Policy::find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(policy))
}

fn delete(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Policy::find(&tx, org, id)?;
    let channels = tx
        .prepare(
            "SELECT c.name,c.config FROM notification_channels c JOIN projects p ON p.id=c.project_id
            WHERE p.organization_id=? AND c.channel_type='escalation' ORDER BY c.name,c.id",
        )?
        .query_map([org], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(String, Value)>>>()?;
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
    tx.execute("DELETE FROM escalation_policies WHERE id=?", [id])?;
    tx.commit()?;
    Ok(Json(json!({"message": "Escalation policy deleted"})))
}
