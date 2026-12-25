//! Signing in on another device (RFC 8628): the CLI shows a code, and the user approves it in the
//! dashboard while the CLI polls the token endpoint.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    http::HeaderMap,
    routing::{get, post},
};
use chrono::{TimeDelta, Utc};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    controllers::oauth,
    error::{Error, Result, err},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body, Query, Raw},
    },
    models::{credential::Scope, oauth::Waiting},
    repositories::transactional::{
        device_authorizations::{self, NewDevice},
        users,
    },
    services::{
        credentials,
        oauth::{Grant, Grantee, TokenSet},
    },
    time::{date, stamp},
};

const LIFETIME: TimeDelta = TimeDelta::minutes(10);
/// How often a device may ask, and how much longer it waits each time it asks too soon.
const INTERVAL_SECONDS: i64 = 5;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/device", get(allow(Role::User, show)))
        .route("/api/device/approve", post(allow(Role::User, approve)))
        .route("/api/device/deny", post(allow(Role::User, deny)))
}

/// What the device itself calls, besides the token endpoint.
pub fn client_routes() -> Router<Arc<App>> {
    Router::new().route(
        "/api/auth/device/authorize",
        post(public(start).per_ip(10).body_limit(64 << 10)),
    )
}

/// A program that may sign in this way.
struct Client {
    id: &'static str,
    name: &'static str,
    scope: Scope,
}

const CLIENTS: [Client; 3] = [
    Client {
        id: "traceway-cli",
        name: "Traceway CLI",
        scope: Scope::Read,
    },
    Client {
        id: "traceway-cli-write",
        name: "Traceway Write CLI",
        scope: Scope::Write,
    },
    Client {
        id: "traceway-mcp",
        name: "Traceway MCP",
        scope: Scope::Read,
    },
];

impl Client {
    fn find(id: &str) -> Result<&'static Self> {
        CLIENTS
            .iter()
            .find(|client| client.id == id)
            .ok_or_else(|| err(400, "invalid_client"))
    }
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Start {
    /// The first CLIs did not say who they are.
    client_id: String,
}

fn start(
    State(app): State<Arc<App>>,
    BaseUrl(base): BaseUrl,
    headers: HeaderMap,
    Raw(body): Raw,
) -> Result<Json<Value>> {
    let request: Start = oauth::parameters(&headers, &body).unwrap_or_default();
    let client = match request.client_id.as_str() {
        "" => &CLIENTS[0],
        id => Client::find(id)?,
    };
    let device_code = credentials::opaque("");
    let user_code = new_user_code();
    let at = Utc::now();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    device_authorizations::delete_expired(&tx, &stamp(at))?;
    let new = NewDevice {
        hash: &credentials::hash(&device_code),
        user_code: &user_code,
        client: client.id,
        expires_at: &stamp(at + LIFETIME),
    };
    device_authorizations::insert(&tx, &new, &stamp(at))?;
    tx.commit()?;
    let page = format!("{base}/device");
    Ok(Json(json!({
        "device_code": device_code,
        "user_code": user_code,
        "verification_uri": page,
        "verification_uri_complete": format!("{page}?user_code={user_code}"),
        "expires_in": LIFETIME.num_seconds(),
        "interval": INTERVAL_SECONDS,
    })))
}

/// Eight characters that are easy to tell apart and to type.
fn new_user_code() -> String {
    const ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    let mut code: String = Uuid::new_v4().as_bytes()[..8]
        .iter()
        .map(|byte| char::from(ALPHABET[usize::from(byte & 31)]))
        .collect();
    code.insert(4, '-');
    code
}

fn find(db: &Connection, user_code: &str) -> Result<Waiting> {
    if user_code.is_empty() {
        return Err(err(400, "user_code is required"));
    }
    let waiting =
        device_authorizations::by_user_code(db, user_code)?.ok_or_else(|| err(404, "not_found"))?;
    if date(&waiting.expires_at)? < Utc::now() {
        return Err(err(410, "expired"));
    }
    Ok(waiting)
}

fn show(State(app): State<Arc<App>>, user: Identity, query: Query) -> Result<Json<Value>> {
    let code = query.text("user_code").to_uppercase();
    let db = app.read()?;
    let waiting = find(&db, &code)?;
    let client = Client::find(&waiting.client)?;
    Ok(Json(json!({
        "user_code": code,
        "status": waiting.status,
        "clientName": client.name,
        "scope": client.scope,
        "requestedAt": waiting.created_at,
        "expiresAt": waiting.expires_at,
        "grantee": Grantee::read(&db, user.id)?,
    })))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Decision {
    user_code: String,
}

fn approve(
    State(app): State<Arc<App>>,
    user: Identity,
    Body(decision): Body<Decision>,
) -> Result<Json<Value>> {
    decide(&app, &decision, "approved", Some(user.id))
}

fn deny(
    State(app): State<Arc<App>>,
    _: Identity,
    Body(decision): Body<Decision>,
) -> Result<Json<Value>> {
    decide(&app, &decision, "denied", None)
}

fn decide(
    app: &App,
    decision: &Decision,
    status: &str,
    grantee: Option<i64>,
) -> Result<Json<Value>> {
    let code = decision.user_code.to_uppercase();
    let db = app.db()?;
    find(&db, &code)?;
    if !device_authorizations::decide(&db, &code, status, grantee)? {
        return Err(err(404, "not_found"));
    }
    Ok(Json(json!({"status": status})))
}

/// Answers a device that asks whether its user approved it yet.
pub fn poll(app: &App, device_code: &str) -> Result<TokenSet> {
    let digest = credentials::hash(device_code);
    let at = Utc::now();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let device =
        device_authorizations::by_device_code(&tx, &digest, &stamp(at))?.ok_or_else(expired)?;
    match device.status.as_str() {
        "approved" => {
            let user = device.user.ok_or_else(denied)?;
            let tokens = redeem(app, &tx, &digest, Client::find(&device.client)?, user)?;
            tx.commit()?;
            Ok(tokens)
        }
        "pending" => {
            let too_soon = match device.last_polled_at {
                Some(polled) => (at - date(&polled)?).num_seconds() < device.interval_seconds,
                None => false,
            };
            let longer = if too_soon { INTERVAL_SECONDS } else { 0 };
            device_authorizations::set_polled(&tx, &digest, longer, &stamp(at))?;
            tx.commit()?;
            Err(err(
                400,
                if too_soon {
                    "slow_down"
                } else {
                    "authorization_pending"
                },
            ))
        }
        _ => Err(denied()),
    }
}

fn redeem(
    app: &App,
    tx: &Connection,
    digest: &str,
    client: &Client,
    user: i64,
) -> Result<TokenSet> {
    let email = users::email(tx, user)?.ok_or_else(denied)?;
    if !device_authorizations::delete(tx, digest)? {
        return Err(expired());
    }
    Grant::new(user, email, client.scope, client.id).issue(app, tx)
}

fn expired() -> Error {
    err(400, "expired_token")
}

fn denied() -> Error {
    err(400, "access_denied")
}
