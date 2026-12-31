//! Credentials a user hands out: personal access tokens, and the programs that are signed in.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get},
};
use chrono::{TimeDelta, Utc};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, err, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::credential::{Connection, PersonalToken, Scope},
    repositories::transactional::{
        personal_access_tokens::{self, NewToken},
        refresh_tokens,
    },
    services::credentials,
    time::{now, stamp},
};

const MAX_DAYS: i64 = 3650;
const MAX_WRITE_DAYS: i64 = 90;
/// How much of a token is shown, so that its owner recognizes it.
const PREFIX: usize = 12;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/personal-access-tokens",
            get(allow(Role::User, list).agents_read())
                .post(allow(Role::User, create).agents_write()),
        )
        .route(
            "/api/personal-access-tokens/{id}",
            delete(allow(Role::User, revoke)),
        )
        .route(
            "/api/me/agent-connections",
            get(allow(Role::User, connections)),
        )
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Create {
    name: String,
    scope: String,
    expires_in_days: Option<i64>,
}

fn create(
    State(app): State<Arc<App>>,
    user: Identity,
    Body(input): Body<Create>,
) -> Result<(StatusCode, Json<Value>)> {
    let name = input.name.trim();
    if name.is_empty() {
        return Err(validation("Name is required"));
    }
    if name.chars().count() > 100 {
        return Err(validation("Name must be 100 characters or fewer"));
    }
    let days = input.expires_in_days;
    if days.is_some_and(|days| !(1..=MAX_DAYS).contains(&days)) {
        return Err(validation("Expiry must be between 1 and 3650 days"));
    }
    let scope = match input.scope.trim() {
        "" | "read" | "traceway:read" => Scope::Read,
        "write" | "traceway:write" => Scope::Write,
        _ => return Err(validation("Access must be read or write")),
    };
    if scope == Scope::Write {
        if user.is_agent() {
            return Err(err(
                403,
                "The CLI, MCP clients and personal access tokens can create read tokens only. Create a write token in the dashboard under Account > Personal Access Tokens.",
            ));
        }
        if days.is_none_or(|days| days > MAX_WRITE_DAYS) {
            return Err(validation("Write tokens must expire within 90 days"));
        }
    }
    let token = credentials::opaque(match scope {
        Scope::Read => "twp_",
        Scope::Write => "tww_",
    });
    let prefix = &token[..PREFIX];
    let id = Uuid::new_v4().to_string();
    let created = Utc::now();
    let expires = days.map(|days| stamp(created + TimeDelta::days(days)));
    let new = NewToken {
        id: &id,
        hash: &credentials::hash(&token),
        prefix,
        user: user.id,
        name,
        scope,
        expires_at: expires.as_deref(),
    };
    personal_access_tokens::insert(&*app.db()?, &new, &stamp(created))?;
    let created = json!({
        "id": id,
        "name": name,
        "prefix": prefix,
        "token": token,
        "scope": scope,
        "createdAt": created,
        "expiresAt": expires,
    });
    Ok((StatusCode::CREATED, Json(created)))
}

fn list(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Vec<PersonalToken>>> {
    let tokens = personal_access_tokens::list(&*app.read()?, user.id)?;
    Ok(Json(tokens))
}

fn revoke(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<String>,
) -> Result<Json<Value>> {
    if !personal_access_tokens::revoke(&*app.db()?, user.id, &id)? {
        return Err(err(404, "not_found"));
    }
    Ok(Json(json!({"status": "revoked"})))
}

fn connections(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Vec<Connection>>> {
    let mut connections = refresh_tokens::connections(&*app.read()?, user.id, &now())?;
    let mut seen = HashSet::new();
    connections.retain(|connection| seen.insert(connection.id.clone()));
    Ok(Json(connections))
}
