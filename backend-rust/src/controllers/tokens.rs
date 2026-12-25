//! Credentials a user hands out: personal access tokens, and the programs that are signed in.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get},
};
use chrono::{TimeDelta, Utc};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, err, validation},
    middleware::{
        auth::{self, Identity, Scope},
        endpoint::{Role, allow},
        extract::Body,
    },
    time::{display_date, now, stamp},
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
    let token = auth::opaque(match scope {
        Scope::Read => "twp_",
        Scope::Write => "tww_",
    });
    let prefix = &token[..PREFIX];
    let id = Uuid::new_v4().to_string();
    let created = Utc::now();
    let expires = days.map(|days| stamp(created + TimeDelta::days(days)));
    app.db()?.execute(
        "INSERT INTO personal_access_tokens
            (id,token_hash,prefix,user_id,name,scope,revoked,expires_at,created_at)
         VALUES(?,?,?,?,?,?,false,?,?)",
        params![
            id,
            auth::hash(&token),
            prefix,
            user.id,
            name,
            scope,
            expires,
            stamp(created)
        ],
    )?;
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Token {
    id: String,
    prefix: String,
    name: String,
    scope: Scope,
    last_used_at: Option<String>,
    expires_at: Option<String>,
    created_at: String,
}

fn list(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Vec<Token>>> {
    let tokens = app
        .read()?
        .prepare_cached(
            "SELECT id,prefix,name,scope,last_used_at,expires_at,created_at
             FROM personal_access_tokens WHERE user_id=? AND revoked=false
             ORDER BY created_at DESC",
        )?
        .query_map([user.id], |row| {
            Ok(Token {
                id: row.get(0)?,
                prefix: row.get(1)?,
                name: row.get(2)?,
                scope: row.get(3)?,
                last_used_at: row.get::<_, Option<String>>(4)?.map(display_date),
                expires_at: row.get::<_, Option<String>>(5)?.map(display_date),
                created_at: display_date(row.get(6)?),
            })
        })?
        .collect::<rusqlite::Result<_>>()?;
    Ok(Json(tokens))
}

fn revoke(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<String>,
) -> Result<Json<Value>> {
    let revoked = app.db()?.execute(
        "UPDATE personal_access_tokens SET revoked=true WHERE user_id=? AND id=? AND revoked=false",
        params![user.id, id],
    )?;
    if revoked == 0 {
        return Err(err(404, "not_found"));
    }
    Ok(Json(json!({"status": "revoked"})))
}

/// A program that can still refresh its access.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Connection {
    /// The family of its refresh tokens.
    id: String,
    client_id: String,
    client_name: String,
    scope: Scope,
    last_active_at: String,
}

fn connections(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Vec<Connection>>> {
    let mut connections = app
        .read()?
        .prepare_cached(
            "SELECT rt.family_id,rt.client_id,COALESCE(oc.name,''),rt.scope,rt.created_at
             FROM refresh_tokens rt LEFT JOIN oauth_clients oc ON oc.id=rt.client_id
             WHERE rt.user_id=? AND rt.revoked=false AND rt.used=false AND rt.expires_at>?
             ORDER BY rt.created_at DESC",
        )?
        .query_map(params![user.id, now()], |row| {
            Ok(Connection {
                id: row.get(0)?,
                client_id: row.get(1)?,
                client_name: row.get(2)?,
                scope: row.get(3)?,
                last_active_at: display_date(row.get(4)?),
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut seen = HashSet::new();
    connections.retain(|connection| seen.insert(connection.id.clone()));
    Ok(Json(connections))
}
