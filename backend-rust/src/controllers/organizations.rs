//! Creating an organization: at registration, after a first sign-in through SSO, or by someone who
//! was removed from their last one.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, StatusCode},
    routing::{get, post},
};
use chrono::Utc;
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};

use super::{
    account::Bundle,
    projects::{self, Framework},
};
use crate::{
    Connection,
    app::App,
    config::cloud_mode,
    controllers::sso,
    error::{Result, err, invalid, validation},
    ext,
    middleware::{
        auth::{self, Identity},
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body},
    },
    time::stamp,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/has-organizations", get(public(has_any)))
        .route("/api/organizations", post(allow(Role::User, create)))
        .route(
            "/api/auth/finish-setup",
            post(allow(Role::User, finish_setup)),
        )
}

/// What the sign-in page of a self-hosted instance asks, to offer registration on a new one.
fn has_any(State(app): State<Arc<App>>) -> Result<Json<Value>> {
    if cloud_mode() {
        return Err(err(404, "Not found"));
    }
    let any = exists(&*app.read()?)?;
    Ok(Json(json!({"hasOrganizations": any})))
}

fn exists(db: &Connection) -> Result<bool> {
    Ok(db
        .prepare_cached("SELECT 1 FROM organizations")?
        .exists([])?)
}

/// Whether there may be another organization: a self-hosted instance has one.
pub fn may_found(db: &Connection) -> Result<bool> {
    Ok(cloud_mode() || !exists(db)?)
}

/// Creates an organization that belongs to `owner`, which an extension can refuse.
pub fn found(
    tx: &Connection,
    owner: ext::CreatedUser,
    name: &str,
    timezone: &str,
    cookies: &str,
) -> Result<i64> {
    let created_at = Utc::now();
    let at = stamp(created_at);
    tx.execute(
        "INSERT INTO organizations(name,timezone,created_at) VALUES (?,?,?)",
        params![name, timezone, at],
    )?;
    let id = tx.last_insert_rowid();
    tx.execute(
        "INSERT INTO organization_users(user_id,organization_id,role,created_at)
         VALUES (?,?,'owner',?)",
        params![owner.id, id, at],
    )?;
    let organization = ext::CreatedOrg {
        id,
        name: name.into(),
        timezone: timezone.into(),
        created_at,
    };
    ext::organization_created(tx, organization, owner, cookies)?;
    Ok(id)
}

/// The project an organization starts with, when its owner describes one.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct FirstProject {
    project_name: String,
    framework: String,
}

impl FirstProject {
    pub fn checked(&self) -> Result<Option<(&str, Framework)>> {
        match (self.project_name.as_str(), self.framework.as_str()) {
            ("", "") => Ok(None),
            ("", _) | (_, "") => Err(err(
                400,
                "projectName and framework must be provided together",
            )),
            (name, framework) => Framework::parse(framework)
                .map(|framework| Some((name, framework)))
                .map_err(|unknown| unknown.with_status(StatusCode::BAD_REQUEST)),
        }
    }
}

fn account(tx: &Connection, id: i64) -> Result<ext::CreatedUser> {
    tx.query_row("SELECT email,name FROM users WHERE id=?", [id], |row| {
        Ok(ext::CreatedUser {
            id,
            email: row.get(0)?,
            name: row.get(1)?,
        })
    })
    .optional()?
    .ok_or_else(|| err(401, ""))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Create {
    name: String,
    timezone: String,
}

fn create(
    State(app): State<Arc<App>>,
    user: Identity,
    headers: HeaderMap,
    Body(input): Body<Create>,
) -> Result<(StatusCode, Json<Value>)> {
    if input.name.is_empty() {
        return Err(err(400, "Organization name is required"));
    }
    let name = input.name.trim();
    if !(1..=100).contains(&name.chars().count()) {
        return Err(validation(
            "Organization name must be between 1 and 100 characters",
        ));
    }
    let timezone = match input.timezone.trim() {
        "" => "UTC",
        timezone => timezone,
    };
    if timezone.parse::<chrono_tz::Tz>().is_err() {
        return Err(validation("Invalid timezone"));
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    ext::limit_organization(&tx, user.id)?;
    if !may_found(&tx)? {
        return Err(validation(
            "This instance already has an organization. Ask an administrator to invite you to it.",
        ));
    }
    let owner = account(&tx, user.id)?;
    let id = found(&tx, owner, name, timezone, &sso::other_cookies(&headers))?;
    tx.commit()?;
    let created = json!({"id": id, "name": name, "role": "owner", "timezone": timezone});
    Ok((StatusCode::CREATED, Json(created)))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct FinishSetup {
    organization_name: String,
    timezone: String,
    #[serde(flatten)]
    project: FirstProject,
}

fn finish_setup(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
    headers: HeaderMap,
    Body(input): Body<FinishSetup>,
) -> Result<(StatusCode, Json<Bundle>)> {
    let (name, timezone) = (input.organization_name.trim(), input.timezone.trim());
    if name.is_empty() || timezone.is_empty() {
        return Err(invalid());
    }
    let project = input.project.checked()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let owner = account(&tx, user.id)?;
    if tx
        .prepare("SELECT 1 FROM organization_users WHERE user_id=?")?
        .exists([user.id])?
    {
        return Err(err(409, "Setup already complete"));
    }
    if !may_found(&tx)? {
        return Err(err(
            409,
            "An organization already exists. Please ask an admin to invite you.",
        ));
    }
    let email = owner.email.clone();
    let organization = found(&tx, owner, name, timezone, &sso::other_cookies(&headers))?;
    if let Some((name, framework)) = project {
        projects::insert(&tx, organization, name, framework, user.id)?;
    }
    let mut bundle = Bundle::read(&tx, user.id, &base)?.with_first_project();
    bundle.token = auth::session_token(&app, user.id, &email)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(bundle)))
}
