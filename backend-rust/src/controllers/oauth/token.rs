//! The token endpoint: it exchanges the code of an approved request, the code of an approved device
//! or a refresh token for a short access token and the next refresh token.
//!
//! What a refused grant changed is committed before the refusal is answered: a code is used up, a
//! device has polled, a stolen family is revoked.

use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, header},
    routing::post,
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use chrono::{TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use url::form_urlencoded;
use uuid::Uuid;

use super::{check_resource, is_pkce};
use crate::{
    Connection,
    app::App,
    controllers::device,
    error::{Error, Result, err},
    middleware::{
        auth::{ACCESS_SECONDS, hash, opaque, sign_token},
        endpoint::public,
        extract::{BaseUrl, ClientIp, Raw, json as parse, text},
    },
    models::credential::Scope,
    time::{date, display_date, now, stamp},
    unwind::Lock,
};

const REFRESH_DAYS: i64 = 90;
/// How long the client that lost the answer to a refresh may ask for it again.
const GRACE: Duration = Duration::from_secs(30);
const PER_MINUTE: u32 = 60;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/auth/token",
            post(public(exchange).body_limit(64 << 10)),
        )
        .route(
            "/api/auth/device/token",
            post(public(exchange).body_limit(64 << 10)),
        )
}

pub fn logout_routes() -> Router<Arc<App>> {
    Router::new().route(
        "/api/auth/logout",
        post(public(logout).per_ip(20).body_limit(64 << 10)),
    )
}

/// The parameters of an OAuth request, which is a form by the standard and JSON in our own clients.
pub fn parameters<T: DeserializeOwned>(headers: &HeaderMap, body: &[u8]) -> Result<T> {
    let form = text(headers, header::CONTENT_TYPE)
        .split(';')
        .next()
        .is_some_and(|kind| {
            kind.trim()
                .eq_ignore_ascii_case("application/x-www-form-urlencoded")
        });
    let parsed = if form {
        let mut fields = Map::new();
        for (key, value) in form_urlencoded::parse(body) {
            fields.entry(key).or_insert_with(|| Value::from(value));
        }
        serde_json::from_value(Value::Object(fields)).map_err(|_| invalid_request())
    } else {
        parse(body)
    };
    parsed.map_err(|_| invalid_request())
}

fn invalid_request() -> Error {
    err(400, "invalid_request")
}

fn invalid_grant() -> Error {
    err(400, "invalid_grant")
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Request {
    grant_type: String,
    refresh_token: String,
    device_code: String,
    #[serde(flatten)]
    code: CodeExchange,
}

impl Request {
    fn is_device(&self) -> bool {
        matches!(
            self.grant_type.as_str(),
            "device_code" | "urn:ietf:params:oauth:grant-type:device_code"
        )
    }
}

fn exchange(
    State(app): State<Arc<App>>,
    ClientIp(ip): ClientIp,
    BaseUrl(base): BaseUrl,
    headers: HeaderMap,
    Raw(body): Raw,
) -> Result<Json<TokenSet>> {
    let request = parameters::<Request>(&headers, &body);
    // Both paths count as one, and a request nobody can read counts too.
    let allowed = app
        .limits
        .check(format!("{ip} token"), PER_MINUTE, Duration::from_secs(60));
    if let Err(refused) = allowed {
        // A device waits and polls on when it is told to slow down (RFC 8628, 3.5). Any other client
        // would give up on a 400.
        let polling = request.is_ok_and(|request| request.is_device());
        return Err(if polling {
            err(400, "slow_down")
        } else {
            refused
        });
    }
    let request = request?;
    let tokens = match request.grant_type.as_str() {
        _ if request.is_device() => device::poll(&app, &request.device_code),
        "authorization_code" => request.code.redeem(&app, &base),
        "refresh_token" => refresh(&app, &request.refresh_token),
        _ => Err(err(400, "unsupported_grant_type")),
    };
    tokens.map(Json)
}

/// What a client gets, by the names of RFC 6749.
#[derive(Clone, Serialize)]
pub struct TokenSet {
    pub access_token: String,
    pub refresh_token: String,
    token_type: &'static str,
    expires_in: i64,
    email: String,
    scope: Scope,
}

/// What a user let a client do. Its refresh tokens replace each other and are one family.
pub struct Grant {
    user: i64,
    email: String,
    scope: Scope,
    client: String,
    family: String,
}

impl Grant {
    pub fn new(user: i64, email: String, scope: Scope, client: impl Into<String>) -> Self {
        Self {
            user,
            email,
            scope,
            client: client.into(),
            family: Uuid::new_v4().to_string(),
        }
    }

    pub fn issue(self, app: &App, db: &Connection) -> Result<TokenSet> {
        let scope = self.scope.as_str();
        let access_token = sign_token(
            app,
            self.user,
            &self.email,
            scope,
            &self.client,
            ACCESS_SECONDS,
        )?;
        let refresh_token = opaque("twr_");
        db.execute(
            "INSERT INTO refresh_tokens(token_hash,family_id,user_id,client_id,scope,expires_at,
                created_at)
             VALUES (?,?,?,?,?,?,?)",
            params![
                hash(&refresh_token),
                self.family,
                self.user,
                self.client,
                self.scope,
                stamp(Utc::now() + TimeDelta::days(REFRESH_DAYS)),
                now()
            ],
        )?;
        Ok(TokenSet {
            access_token,
            refresh_token,
            token_type: "Bearer",
            expires_in: ACCESS_SECONDS,
            email: self.email,
            scope: self.scope,
        })
    }
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct CodeExchange {
    code: String,
    client_id: String,
    code_verifier: String,
    redirect_uri: String,
    resource: String,
}

impl CodeExchange {
    fn redeem(&self, app: &App, base: &str) -> Result<TokenSet> {
        check_resource(base, &self.resource)?;
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let approved = tx
            .query_row(
                "DELETE FROM authorization_codes WHERE code_hash=?
                 RETURNING user_id,client_id,redirect_uri,code_challenge,scope,expires_at",
                [hash(&self.code)],
                |row| {
                    Ok(Approved {
                        user: row.get(0)?,
                        client: row.get(1)?,
                        redirect_uri: row.get(2)?,
                        challenge: row.get(3)?,
                        scope: row.get(4)?,
                        expires: row.get(5)?,
                    })
                },
            )
            .optional()?
            .ok_or_else(invalid_grant)?;
        let email: Option<String> = tx
            .query_row(
                "SELECT email FROM users WHERE id=?",
                [approved.user],
                |row| row.get(0),
            )
            .optional()?;
        let tokens = match email {
            Some(email) if approved.is_for(self)? => {
                let grant = Grant::new(approved.user, email, approved.scope, approved.client);
                Ok(grant.issue(app, &tx)?)
            }
            _ => Err(invalid_grant()),
        };
        tx.commit()?;
        tokens
    }
}

/// An authorization code as it was given out.
struct Approved {
    user: i64,
    client: String,
    redirect_uri: String,
    challenge: String,
    scope: Scope,
    expires: String,
}

impl Approved {
    fn is_for(&self, request: &CodeExchange) -> Result<bool> {
        let proof = URL_SAFE_NO_PAD.encode(Sha256::digest(&request.code_verifier));
        Ok(self.client == request.client_id
            && self.redirect_uri == request.redirect_uri
            && is_pkce(&request.code_verifier)
            && bool::from(proof.as_bytes().ct_eq(self.challenge.as_bytes()))
            && date(&display_date(self.expires.clone()))? > Utc::now())
    }
}

/// The answers to the refreshes of the last moments, by the hash of the token they used up.
#[derive(Default)]
pub struct Rotations(Mutex<HashMap<String, (Instant, TokenSet)>>);

impl Rotations {
    fn keep(&self, digest: String, tokens: TokenSet) {
        let mut answers = self.0.guard();
        answers.retain(|_, (at, _)| at.elapsed() < GRACE);
        answers.insert(digest, (Instant::now(), tokens));
    }

    fn find(&self, digest: &str) -> Option<TokenSet> {
        let answers = self.0.guard();
        let (at, tokens) = answers.get(digest)?;
        (at.elapsed() < GRACE).then(|| tokens.clone())
    }
}

fn refresh(app: &App, token: &str) -> Result<TokenSet> {
    let digest = hash(token);
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (grant, revoked, expires) = tx
        .query_row(
            "SELECT t.user_id,u.email,t.client_id,t.scope,t.family_id,t.revoked,t.expires_at
             FROM refresh_tokens t JOIN users u ON u.id=t.user_id WHERE t.token_hash=?",
            [&digest],
            |row| {
                let grant = Grant {
                    user: row.get(0)?,
                    email: row.get(1)?,
                    client: row.get(2)?,
                    scope: row.get(3)?,
                    family: row.get(4)?,
                };
                Ok((grant, row.get::<_, bool>(5)?, row.get::<_, String>(6)?))
            },
        )
        .optional()?
        .ok_or_else(invalid_grant)?;
    if !revoked && date(&display_date(expires))? <= Utc::now() {
        return Err(invalid_grant());
    }
    if use_up(&tx, &digest)? {
        let tokens = grant.issue(app, &tx)?;
        tx.commit()?;
        app.rotations.keep(digest, tokens.clone());
        return Ok(tokens);
    }
    if used_just_now(&tx, &digest)? {
        return app.rotations.find(&digest).ok_or_else(invalid_grant);
    }
    // Two parties hold this token, and nothing tells which of them is the client.
    tx.execute(
        "UPDATE refresh_tokens SET revoked=true WHERE family_id=?",
        [&grant.family],
    )?;
    tx.commit()?;
    Err(invalid_grant())
}

/// Marks a token as used, which succeeds once even when two instances try.
fn use_up(tx: &Connection, digest: &str) -> Result<bool> {
    let changed = tx.execute(
        "UPDATE refresh_tokens SET used=true,used_at=?
         WHERE token_hash=? AND used=false AND revoked=false",
        params![now(), digest],
    )?;
    Ok(changed > 0)
}

fn used_just_now(tx: &Connection, digest: &str) -> Result<bool> {
    let used_at: Option<String> = tx
        .query_row(
            "SELECT used_at FROM refresh_tokens WHERE token_hash=? AND revoked=false",
            [digest],
            |row| row.get(0),
        )
        .optional()?
        .flatten();
    Ok(used_at
        .and_then(|at| date(&display_date(at)).ok())
        .is_some_and(|at| (Utc::now() - at).to_std().unwrap_or_default() <= GRACE))
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Logout {
    refresh_token: String,
}

/// Revokes the whole family of a token. A client is logged out whatever it sent (RFC 7009, 2.2).
fn logout(State(app): State<Arc<App>>, headers: HeaderMap, Raw(body): Raw) -> Result<Json<Value>> {
    let request: Logout = parameters(&headers, &body).unwrap_or_default();
    app.db()?.execute(
        "UPDATE refresh_tokens SET revoked=true WHERE family_id IN
            (SELECT family_id FROM refresh_tokens WHERE token_hash=?)",
        [hash(&request.refresh_token)],
    )?;
    Ok(Json(json!({"status": "ok"})))
}
