//! Setting up projects from a terminal: `traceway-setup` proposes a plan with a short-lived token, and
//! somebody in the dashboard decides on it.

use std::{sync::Arc, time::Duration};

use axum::{
    Json, Router,
    extract::{FromRequestParts, Path, State},
    http::{StatusCode, request::Parts},
    routing::{get, post},
};
use chrono::{TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    controllers::projects,
    db::peers::changed,
    error::{Error, Result, err, internal, validation},
    ext,
    middleware::{
        auth::{self, Identity},
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body, Query, bearer},
        origin,
        scope::blocking,
    },
    models::{organization::OrgRole, project::Framework},
    repositories::transactional::organizations,
    time::{display_date, now, stamp},
};
use traceway_cli::plan;

const TOKEN_LIFETIME: TimeDelta = TimeDelta::hours(6);
const MINUTE: Duration = Duration::from_secs(60);
const HOUR: Duration = Duration::from_secs(3600);

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/setup/session", get(public(session).per_ip(60)))
        .route(
            "/api/setup/plan",
            get(public(plan_status).per_ip(60))
                .put(public(propose).per_ip(20).body_limit(64 << 10)),
        )
        .route(
            "/api/setup-tokens",
            post(allow(Role::User, new_token).per_user(10, HOUR)),
        )
        .route("/api/projects/batch", post(allow(Role::User, create_all)))
        .route(
            "/api/setup/drafts",
            get(allow(Role::User, draft).per_user(60, MINUTE)),
        )
        .route(
            "/api/setup/drafts/{id}/approve",
            post(allow(Role::User, approve)),
        )
        .route(
            "/api/setup/drafts/{id}/reject",
            post(allow(Role::User, reject)),
        )
}

/// Refuses who may not add projects to an organization.
fn check_writer(db: &Connection, organization: i64, user: i64) -> Result<()> {
    match organizations::role(db, organization, user)? {
        None => Err(err(404, "Organization not found")),
        Some(OrgRole::Readonly) => Err(err(403, "You have read-only access to this organization")),
        Some(_) => Ok(()),
    }
}

/// A project as a plan names it. What else the plan says about it is for the program that wrote it.
#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct Planned {
    name: String,
    framework: String,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct Plan<P> {
    projects: Vec<P>,
}

/// Where a project's token goes, and how the project is deployed.
#[derive(Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Proposed {
    #[serde(flatten)]
    project: Planned,
    env_file: Option<String>,
    env_var: Option<String>,
    env_format: Option<String>,
    url_env_var: Option<String>,
    upload_token_env_file: Option<String>,
    upload_token_env_var: Option<String>,
    deployment: Option<Deployment>,
}

#[derive(Serialize, Deserialize)]
struct Deployment {
    platform: Option<String>,
    instructions: Option<String>,
}

impl<P: Serialize> Plan<P> {
    /// The plan as it is stored, by the rules the setup program checks it with too.
    fn checked(&self) -> Result<Value> {
        let plan = plan::validate(&json!(self), std::path::Path::new(""))
            .map_err(|problem| validation(&problem))?;
        for project in Plan::<Planned>::stored(plan.clone())?.projects {
            Framework::parse(&project.framework)?;
        }
        Ok(plan)
    }
}

impl Plan<Planned> {
    fn stored(plan: Value) -> Result<Self> {
        serde_json::from_value(plan).map_err(internal)
    }

    /// Creates the projects that are not there yet.
    fn carry_out(&self, tx: &Connection, organization: i64, user: i64) -> Result<Vec<Outcome>> {
        self.projects
            .iter()
            .map(|project| project.create(tx, organization, user))
            .collect()
    }
}

/// What became of a project of a plan.
#[derive(Serialize, Deserialize)]
struct Outcome {
    id: String,
    status: Status,
}

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Status {
    Created,
    Existing,
}

impl Planned {
    fn create(&self, tx: &Connection, organization: i64, user: i64) -> Result<Outcome> {
        let framework = Framework::parse(&self.framework)?;
        let existing: Option<(String, String)> = tx
            .query_row(
                "SELECT id,framework FROM projects WHERE organization_id=? AND name=?
                 ORDER BY created_at LIMIT 1",
                params![organization, self.name],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?;
        let Some((id, current)) = existing else {
            ext::limit_project(tx, organization)?;
            return Ok(Outcome {
                id: projects::insert(tx, organization, &self.name, framework, user)?,
                status: Status::Created,
            });
        };
        if current != framework.name() {
            return Err(validation(&format!(
                "Project {} already exists with framework {current}; requested {}",
                self.name, self.framework
            )));
        }
        if framework.uploads_symbols() {
            tx.execute(
                "UPDATE projects SET source_map_token=? WHERE id=? AND source_map_token IS NULL",
                params![projects::new_token(), id],
            )?;
            changed(tx, "project_cache_changed", &id)?;
        }
        Ok(Outcome {
            id,
            status: Status::Existing,
        })
    }
}

/// A project with the credentials to set it up.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Credentials {
    id: String,
    name: String,
    framework: String,
    token: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    source_map_token: Option<String>,
    backend_url: String,
    status: Status,
}

impl Credentials {
    /// Of the projects that were not deleted since.
    fn of(
        db: &Connection,
        organization: i64,
        outcomes: &[Outcome],
        base: &str,
    ) -> Result<Vec<Self>> {
        let mut found = Vec::with_capacity(outcomes.len());
        for Outcome { id, status } in outcomes {
            let credentials = db
                .query_row(
                    "SELECT name,framework,token,source_map_token FROM projects
                     WHERE organization_id=? AND id=?",
                    params![organization, id],
                    |row| {
                        Ok(Self {
                            id: id.clone(),
                            name: row.get(0)?,
                            framework: row.get(1)?,
                            token: row.get(2)?,
                            source_map_token: row.get(3)?,
                            backend_url: origin::instance(base),
                            status: *status,
                        })
                    },
                )
                .optional()?;
            found.extend(credentials);
        }
        Ok(found)
    }

    fn of_stored(
        db: &Connection,
        organization: i64,
        outcomes: Option<&str>,
        base: &str,
    ) -> Result<Vec<Self>> {
        let outcomes: Vec<Outcome> =
            serde_json::from_str(outcomes.unwrap_or("[]")).map_err(internal)?;
        Self::of(db, organization, &outcomes, base)
    }
}

/// Whoever holds a setup token.
struct Session {
    user: i64,
    organization: i64,
    organization_name: String,
    email: String,
}

impl FromRequestParts<Arc<App>> for Session {
    type Rejection = Error;
    async fn from_request_parts(parts: &mut Parts, app: &Arc<App>) -> Result<Self> {
        let token = bearer(&parts.headers).to_owned();
        if !token.starts_with("tws_") {
            return Err(err(401, ""));
        }
        let app = app.clone();
        blocking(move || Self::of(&*app.read()?, &token)).await?
    }
}

impl Session {
    fn of(db: &Connection, token: &str) -> Result<Self> {
        db.query_row(
            "SELECT s.user_id,s.organization_id,o.name,u.email FROM setup_tokens s
             JOIN users u ON u.id=s.user_id
             JOIN organizations o ON o.id=s.organization_id
             JOIN organization_users m
                ON m.user_id=s.user_id AND m.organization_id=s.organization_id
             WHERE m.role<>'readonly' AND s.token_hash=? AND s.expires_at>?",
            params![auth::hash(token), now()],
            |row| {
                Ok(Self {
                    user: row.get(0)?,
                    organization: row.get(1)?,
                    organization_name: row.get(2)?,
                    email: row.get(3)?,
                })
            },
        )
        .optional()?
        .ok_or_else(|| err(401, ""))
    }
}

fn session(
    State(app): State<Arc<App>>,
    session: Session,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let projects = db
        .prepare(
            "SELECT id,name,framework FROM projects WHERE organization_id=? ORDER BY created_at",
        )?
        .query_map([session.organization], |row| {
            Ok(json!({
                "id": row.get::<_, String>(0)?,
                "name": row.get::<_, String>(1)?,
                "framework": row.get::<_, String>(2)?,
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({
        "organizationId": session.organization,
        "organizationName": session.organization_name,
        "email": session.email,
        "backendUrl": origin::instance(&base),
        "projects": projects,
    })))
}

/// What became of the last plan.
fn plan_status(
    State(app): State<Arc<App>>,
    session: Session,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let plan: Option<(String, Option<String>, Option<String>)> = db
        .query_row(
            "SELECT status,reject_reason,result FROM setup_plans
             WHERE user_id=? AND organization_id=? ORDER BY created_at DESC LIMIT 1",
            [session.user, session.organization],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .optional()?;
    let Some((status, reason, result)) = plan else {
        return Ok(Json(json!({"status": "none"})));
    };
    Ok(Json(match status.as_str() {
        "approved" => json!({
            "status": status,
            "projects": Credentials::of_stored(&db, session.organization, result.as_deref(), &base)?,
        }),
        "rejected" => json!({"status": status, "reason": reason}),
        _ => json!({"status": status}),
    }))
}

/// Replaces the plan of this user, decided or not.
fn propose(
    State(app): State<Arc<App>>,
    session: Session,
    Body(plan): Body<Plan<Proposed>>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let plan = plan.checked()?;
    tx.execute(
        "DELETE FROM setup_plans WHERE user_id=? AND organization_id=?",
        [session.user, session.organization],
    )?;
    tx.execute(
        "INSERT INTO setup_plans(id,user_id,organization_id,payload,status,created_at)
         VALUES(?,?,?,?,'pending',?)",
        params![
            Uuid::new_v4().to_string(),
            session.user,
            session.organization,
            plan,
            now()
        ],
    )?;
    tx.commit()?;
    Ok(Json(json!({"status": "pending"})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NewToken {
    organization_id: i64,
}

/// Gives the user a token for the setup program, in place of the one they had.
fn new_token(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
    Body(NewToken { organization_id }): Body<NewToken>,
) -> Result<(StatusCode, Json<Value>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check_writer(&tx, organization_id, user.id)?;
    let token = auth::opaque("tws_");
    let prefix = &token[..12];
    let expires = stamp(Utc::now() + TOKEN_LIFETIME);
    tx.execute(
        "DELETE FROM setup_tokens WHERE user_id=? AND organization_id=?",
        [user.id, organization_id],
    )?;
    tx.execute(
        "INSERT INTO setup_tokens(id,token_hash,prefix,user_id,organization_id,created_at,
            expires_at)
         VALUES(?,?,?,?,?,?,?)",
        params![
            Uuid::new_v4().to_string(),
            auth::hash(&token),
            prefix,
            user.id,
            organization_id,
            now(),
            expires
        ],
    )?;
    tx.commit()?;
    let created = json!({
        "token": token,
        "prefix": prefix,
        "expiresAt": expires,
        "organizationId": organization_id,
        "backendUrl": origin::instance(&base),
    });
    Ok((StatusCode::CREATED, Json(created)))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Batch {
    organization_id: i64,
    projects: Vec<Planned>,
}

fn create_all(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
    Body(input): Body<Batch>,
) -> Result<(StatusCode, Json<Value>)> {
    let organization = input.organization_id;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check_writer(&tx, organization, user.id)?;
    let plan = Plan {
        projects: input.projects,
    };
    let outcomes = Plan::stored(plan.checked()?)?.carry_out(&tx, organization, user.id)?;
    let projects = Credentials::of(&tx, organization, &outcomes, &base)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(json!({"projects": projects}))))
}

/// The plan an organization has to decide on, else the last one it decided.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Draft {
    id: String,
    status: String,
    payload: Value,
    created_at: String,
    requested_by_email: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    reject_reason: Option<String>,
    backend_url: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    projects: Option<Vec<Credentials>>,
}

fn draft(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
    query: Query,
) -> Result<Json<Value>> {
    let organization = query
        .text("organizationId")
        .parse()
        .map_err(|_| err(400, "organizationId is required"))?;
    let db = app.read()?;
    check_writer(&db, organization, user.id)?;
    let found = db
        .query_row(
            "SELECT p.id,p.status,p.payload,p.created_at,u.email,p.reject_reason,p.result
             FROM setup_plans p JOIN users u ON u.id=p.user_id WHERE p.organization_id=?
             ORDER BY CASE WHEN p.status='pending' THEN 0 ELSE 1 END,p.created_at DESC LIMIT 1",
            [organization],
            |row| {
                let draft = Draft {
                    id: row.get(0)?,
                    status: row.get(1)?,
                    payload: row.get(2)?,
                    created_at: display_date(row.get(3)?),
                    requested_by_email: row.get(4)?,
                    reject_reason: row
                        .get::<_, Option<String>>(5)?
                        .filter(|reason| !reason.is_empty()),
                    backend_url: origin::instance(&base),
                    projects: None,
                };
                Ok((draft, row.get::<_, Option<String>>(6)?))
            },
        )
        .optional()?;
    let Some((mut draft, result)) = found else {
        return Ok(Json(json!({"draft": null})));
    };
    if let Some(outcomes) = result.filter(|outcomes| !outcomes.is_empty()) {
        draft.projects = Some(Credentials::of_stored(
            &db,
            organization,
            Some(&outcomes),
            &base,
        )?);
    }
    Ok(Json(json!({"draft": draft})))
}

/// The organization and the payload of a plan that `user` may still decide on.
fn undecided(tx: &Connection, id: &str, user: i64) -> Result<(i64, Value)> {
    let (organization, status, payload) = tx
        .query_row(
            "SELECT organization_id,status,payload FROM setup_plans WHERE id=?",
            [id],
            |row| Ok((row.get(0)?, row.get::<_, String>(1)?, row.get(2)?)),
        )
        .optional()?
        .ok_or_else(|| err(404, "Proposal not found"))?;
    check_writer(tx, organization, user)?;
    if status != "pending" {
        return Err(already_decided());
    }
    Ok((organization, payload))
}

fn already_decided() -> Error {
    err(409, "This proposal was already decided")
}

fn approve(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<String>,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (organization, payload) = undecided(&tx, &id, user.id)?;
    let outcomes = Plan::stored(payload)?.carry_out(&tx, organization, user.id)?;
    decide(&tx, &id, user.id, "approved", "", Some(&outcomes))?;
    let projects = Credentials::of(&tx, organization, &outcomes, &base)?;
    tx.commit()?;
    Ok(Json(json!({"projects": projects})))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Rejection {
    reason: String,
}

fn reject(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<String>,
    Body(input): Body<Rejection>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    undecided(&tx, &id, user.id)?;
    let reason = input.reason.trim();
    if reason.chars().count() > 500 {
        return Err(validation("Reason must be 500 characters or fewer"));
    }
    decide(&tx, &id, user.id, "rejected", reason, None)?;
    tx.commit()?;
    Ok(Json(json!({"status": "rejected"})))
}

/// Records a decision, which succeeds once even when two instances try.
fn decide(
    tx: &Connection,
    id: &str,
    user: i64,
    status: &str,
    reason: &str,
    outcomes: Option<&[Outcome]>,
) -> Result<()> {
    let decided = tx.execute(
        "UPDATE setup_plans SET status=?,reject_reason=?,result=?,decided_at=?,decided_by=?
         WHERE id=? AND status='pending'",
        params![
            status,
            reason,
            outcomes.map(|outcomes| json!(outcomes)),
            now(),
            user,
            id
        ],
    )?;
    if decided != 1 {
        return Err(already_decided());
    }
    Ok(())
}
