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
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    controllers::oauth::{self, Grant, TokenSet},
    error::{Error, Result, err},
    middleware::{
        auth::{self, Identity},
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body, Query, Raw},
    },
    models::{credential::Scope, organization::OrgRole},
    time::{date, display_date, stamp},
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
    let device_code = auth::opaque("");
    let user_code = new_user_code();
    let at = Utc::now();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    tx.execute(
        "DELETE FROM device_authorizations WHERE expires_at<?",
        [stamp(at)],
    )?;
    tx.execute(
        "INSERT INTO device_authorizations(device_code_hash,user_code,client_id,expires_at,created_at)
         VALUES(?,?,?,?,?)",
        params![
            auth::hash(&device_code),
            user_code,
            client.id,
            stamp(at + LIFETIME),
            stamp(at)
        ],
    )?;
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

/// A sign-in as the person who approves it sees it.
struct Waiting {
    client: String,
    status: String,
    expires: String,
    created: String,
}

impl Waiting {
    fn find(db: &Connection, user_code: &str) -> Result<Self> {
        if user_code.is_empty() {
            return Err(err(400, "user_code is required"));
        }
        let waiting = db
            .query_row(
                "SELECT client_id,status,expires_at,created_at
                 FROM device_authorizations WHERE user_code=?",
                [user_code],
                |row| {
                    Ok(Self {
                        client: row.get(0)?,
                        status: row.get(1)?,
                        expires: display_date(row.get(2)?),
                        created: display_date(row.get(3)?),
                    })
                },
            )
            .optional()?
            .ok_or_else(|| err(404, "not_found"))?;
        if date(&waiting.expires)? < Utc::now() {
            return Err(err(410, "expired"));
        }
        Ok(waiting)
    }
}

fn show(State(app): State<Arc<App>>, user: Identity, query: Query) -> Result<Json<Value>> {
    let code = query.text("user_code").to_uppercase();
    let db = app.read()?;
    let waiting = Waiting::find(&db, &code)?;
    let client = Client::find(&waiting.client)?;
    Ok(Json(json!({
        "user_code": code,
        "status": waiting.status,
        "clientName": client.name,
        "scope": client.scope,
        "requestedAt": waiting.created,
        "expiresAt": waiting.expires,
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
    Waiting::find(&db, &code)?;
    let decided = db.execute(
        "UPDATE device_authorizations SET status=?,user_id=? WHERE user_code=? AND status='pending'",
        params![status, grantee, code],
    )?;
    if decided == 0 {
        return Err(err(404, "not_found"));
    }
    Ok(Json(json!({"status": status})))
}

/// Answers a device that asks whether its user approved it yet.
pub fn poll(app: &App, device_code: &str) -> Result<TokenSet> {
    let digest = auth::hash(device_code);
    let at = Utc::now();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (client, status, user, polled, interval) = tx
        .query_row(
            "SELECT client_id,status,user_id,last_polled_at,interval_seconds
             FROM device_authorizations WHERE device_code_hash=? AND expires_at>?",
            params![digest, stamp(at)],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, Option<i64>>(2)?,
                    row.get::<_, Option<String>>(3)?,
                    row.get::<_, i64>(4)?,
                ))
            },
        )
        .optional()?
        .ok_or_else(expired)?;
    match status.as_str() {
        "approved" => {
            let user = user.ok_or_else(denied)?;
            let tokens = redeem(app, &tx, &digest, Client::find(&client)?, user)?;
            tx.commit()?;
            Ok(tokens)
        }
        "pending" => {
            let too_soon = match polled {
                Some(polled) => (at - date(&display_date(polled))?).num_seconds() < interval,
                None => false,
            };
            tx.execute(
                "UPDATE device_authorizations
                 SET interval_seconds=interval_seconds+?,last_polled_at=? WHERE device_code_hash=?",
                params![
                    if too_soon { INTERVAL_SECONDS } else { 0 },
                    stamp(at),
                    digest
                ],
            )?;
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
    let email = tx
        .query_row("SELECT email FROM users WHERE id=?", [user], |row| {
            row.get(0)
        })
        .optional()?
        .ok_or_else(denied)?;
    let taken = tx.execute(
        "DELETE FROM device_authorizations WHERE device_code_hash=?",
        [digest],
    )?;
    if taken != 1 {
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

/// Whose access a consent page is about to hand over, and to what.
#[derive(Serialize)]
pub struct Grantee {
    name: String,
    email: String,
    organizations: Vec<Reach>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Reach {
    id: i64,
    name: String,
    role: OrgRole,
    agent_write_enabled: bool,
    project_count: u64,
}

impl Grantee {
    pub fn read(db: &Connection, user: i64) -> Result<Self> {
        let (name, email) =
            db.query_row("SELECT name,email FROM users WHERE id=?", [user], |row| {
                Ok((row.get(0)?, row.get(1)?))
            })?;
        let organizations = db
            .prepare_cached(
                "SELECT o.id,o.name,m.role,o.agent_write_enabled,COUNT(p.id)
                 FROM organization_users m JOIN organizations o ON o.id=m.organization_id
                 LEFT JOIN projects p ON p.organization_id=o.id
                 WHERE m.user_id=? GROUP BY o.id,m.role ORDER BY o.id",
            )?
            .query_map([user], |row| {
                Ok(Reach {
                    id: row.get(0)?,
                    name: row.get(1)?,
                    role: row.get(2)?,
                    agent_write_enabled: row.get(3)?,
                    project_count: row.get(4)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;
        Ok(Self {
            name,
            email,
            organizations,
        })
    }
}
