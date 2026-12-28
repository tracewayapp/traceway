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
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tokio::task::block_in_place;
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    db::peers::changed,
    error::{Error, Result, err, internal, validation},
    ext,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body, Query, bearer},
    },
    models::{
        organization::OrgRole,
        project::Framework,
        setup::{PlanOutcome, Session},
    },
    repositories::transactional::{
        organizations, projects,
        setup_plans::{self, Decision},
        setup_tokens::{self, NewSetupToken},
    },
    services,
    services::{credentials, origin},
    time::{now, stamp},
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
        organizations::lock(tx, organization)?;
        self.projects
            .iter()
            .map(|project| project.create(tx, organization, user))
            .collect()
    }
}

/// Whether `user` may see a project and not its tokens.
fn is_readonly(db: &Connection, user: i64, project: &str) -> Result<bool> {
    let seen = projects::seen_by(db, user, project.to_owned())?;
    Ok(seen.is_none_or(|project| project.readonly))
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
        let existing = projects::by_name(tx, organization, &self.name)?;
        let Some((id, current)) = existing else {
            ext::limit_project(tx, organization)?;
            return Ok(Outcome {
                id: services::projects::create(tx, organization, &self.name, framework, user)?,
                status: Status::Created,
            });
        };
        if current != framework.name() {
            return Err(validation(&format!(
                "Project {} already exists with framework {current}; requested {}",
                self.name, self.framework
            )));
        }
        if is_readonly(tx, user, &id)? {
            return Err(err(
                403,
                &format!("Your role in project {} is read-only", self.name),
            ));
        }
        if framework.uploads_symbols() {
            projects::add_source_map_token(tx, &id, &services::projects::new_token())?;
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
    /// Of the projects that were not deleted since, as `user` may see them.
    fn of(
        db: &Connection,
        (organization, user): (i64, i64),
        outcomes: &[Outcome],
        base: &str,
    ) -> Result<Vec<Self>> {
        let mut found = Vec::with_capacity(outcomes.len());
        for Outcome { id, status } in outcomes {
            let Some(mut project) = projects::credentials(db, organization, id)? else {
                continue;
            };
            if is_readonly(db, user, id)? {
                project.token = projects::HIDDEN_TOKEN.into();
                project.source_map_token = None;
            }
            found.push(Self {
                id: id.clone(),
                name: project.name,
                framework: project.framework,
                token: project.token,
                source_map_token: project.source_map_token,
                backend_url: origin::instance(base),
                status: *status,
            });
        }
        Ok(found)
    }

    fn of_stored(
        db: &Connection,
        reader: (i64, i64),
        outcomes: Option<&str>,
        base: &str,
    ) -> Result<Vec<Self>> {
        let outcomes: Vec<Outcome> =
            serde_json::from_str(outcomes.unwrap_or("[]")).map_err(internal)?;
        Self::of(db, reader, &outcomes, base)
    }
}

/// Whoever holds the setup token of a request.
struct Holder(Session);

impl FromRequestParts<Arc<App>> for Holder {
    type Rejection = Error;
    async fn from_request_parts(parts: &mut Parts, app: &Arc<App>) -> Result<Self> {
        let token = bearer(&parts.headers);
        if !token.starts_with("tws_") {
            return Err(err(401, ""));
        }
        // Extractors may run on a thread of `blocking`, which must not wait for another one.
        block_in_place(|| {
            setup_tokens::session(&*app.read()?, &credentials::hash(token), &now())?
                .map(Self)
                .ok_or_else(|| err(401, ""))
        })
    }
}

fn session(
    State(app): State<Arc<App>>,
    Holder(session): Holder,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let projects: Vec<Value> = projects::with_frameworks(&db, session.organization)?
        .into_iter()
        .map(|(id, name, framework)| json!({"id": id, "name": name, "framework": framework}))
        .collect();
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
    Holder(session): Holder,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let plan = setup_plans::outcome(&db, session.user, session.organization)?;
    let Some(PlanOutcome {
        status,
        reject_reason,
        result,
    }) = plan
    else {
        return Ok(Json(json!({"status": "none"})));
    };
    Ok(Json(match status.as_str() {
        "approved" => json!({
            "status": status,
            "projects": Credentials::of_stored(&db, (session.organization, session.user), result.as_deref(), &base)?,
        }),
        "rejected" => json!({"status": status, "reason": reject_reason}),
        _ => json!({"status": status}),
    }))
}

/// Replaces the plan of this user, decided or not.
fn propose(
    State(app): State<Arc<App>>,
    Holder(session): Holder,
    Body(plan): Body<Plan<Proposed>>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let plan = plan.checked()?;
    organizations::lock(&tx, session.organization)?;
    setup_plans::replace(
        &tx,
        session.user,
        session.organization,
        &Uuid::new_v4().to_string(),
        &plan,
        &now(),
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
    organizations::lock(&tx, organization_id)?;
    let token = credentials::opaque("tws_");
    let prefix = &token[..12];
    let expires = stamp(Utc::now() + TOKEN_LIFETIME);
    let new = NewSetupToken {
        id: &Uuid::new_v4().to_string(),
        hash: &credentials::hash(&token),
        prefix,
        user: user.id,
        organization: organization_id,
        expires_at: &expires,
    };
    setup_tokens::replace(&tx, &new, &now())?;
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

impl Batch {
    /// Unlike the plan of the setup program it may name a project twice, which is there the second time.
    fn plan(self) -> Result<Plan<Planned>> {
        let mut projects = self.projects;
        if projects.is_empty() {
            return Err(validation("At least one project is required"));
        }
        if projects.len() > 20 {
            return Err(validation("At most 20 projects per request"));
        }
        for project in &mut projects {
            project.name = project.name.trim().to_owned();
            services::projects::check_name(&project.name)?;
            Framework::parse(&project.framework)?;
        }
        Ok(Plan { projects })
    }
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
    let outcomes = input.plan()?.carry_out(&tx, organization, user.id)?;
    let projects = Credentials::of(&tx, (organization, user.id), &outcomes, &base)?;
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
    let Some(plan) = setup_plans::of_organization(&db, organization)? else {
        return Ok(Json(json!({"draft": null})));
    };
    let mut draft = Draft {
        id: plan.id,
        status: plan.status,
        payload: plan.payload,
        created_at: plan.created_at,
        requested_by_email: plan.requested_by_email,
        reject_reason: plan.reject_reason.filter(|reason| !reason.is_empty()),
        backend_url: origin::instance(&base),
        projects: None,
    };
    if let Some(outcomes) = plan.result.filter(|outcomes| !outcomes.is_empty()) {
        draft.projects = Some(Credentials::of_stored(
            &db,
            (organization, user.id),
            Some(&outcomes),
            &base,
        )?);
    }
    Ok(Json(json!({"draft": draft})))
}

/// The organization and the payload of a plan that `user` may still decide on.
fn undecided(tx: &Connection, id: &str, user: i64) -> Result<(i64, Value)> {
    let (organization, status, payload) =
        setup_plans::find(tx, id)?.ok_or_else(|| err(404, "Proposal not found"))?;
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
    let projects = Credentials::of(&tx, (organization, user.id), &outcomes, &base)?;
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
    let decision = Decision {
        status,
        reason,
        result: outcomes.map(|outcomes| json!(outcomes)),
        user,
    };
    if !setup_plans::decide(tx, id, &decision, &now())? {
        return Err(already_decided());
    }
    Ok(())
}
