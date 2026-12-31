//! The token endpoint: it exchanges the code of an approved request, the code of an approved device
//! or a refresh token for a short access token and the next refresh token.
//!
//! What a refused grant changed is committed before the refusal is answered: a code is used up, a
//! device has polled, a stolen family is revoked.

use std::{sync::Arc, time::Duration};

use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, header},
    routing::post,
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use chrono::Utc;
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use url::form_urlencoded;

use super::{check_resource, is_pkce};
use crate::{
    Connection,
    app::App,
    controllers::device,
    error::{Error, Result, err},
    middleware::{
        endpoint::public,
        extract::{BaseUrl, ClientIp, Raw, json as parse, text},
    },
    models::oauth::Approved,
    repositories::transactional::{authorization_codes, refresh_tokens, users},
    services::{
        credentials::hash,
        oauth::{GRACE, Grant, TokenSet},
    },
    time::{date, now},
};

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
        let approved =
            authorization_codes::take(&tx, &hash(&self.code))?.ok_or_else(invalid_grant)?;
        let email = users::email(&tx, approved.user)?;
        let tokens = match email {
            Some(email) if is_for(&approved, self)? => {
                let grant = Grant::new(approved.user, email, approved.scope, approved.client);
                Ok(grant.issue(app, &tx)?)
            }
            _ => Err(invalid_grant()),
        };
        tx.commit()?;
        tokens
    }
}

fn is_for(approved: &Approved, request: &CodeExchange) -> Result<bool> {
    let proof = URL_SAFE_NO_PAD.encode(Sha256::digest(&request.code_verifier));
    Ok(approved.client == request.client_id
        && approved.redirect_uri == request.redirect_uri
        && is_pkce(&request.code_verifier)
        && bool::from(proof.as_bytes().ct_eq(approved.challenge.as_bytes()))
        && date(&approved.expires_at)? > Utc::now())
}

fn refresh(app: &App, token: &str) -> Result<TokenSet> {
    let digest = hash(token);
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let stored = refresh_tokens::find(&tx, &digest)?.ok_or_else(invalid_grant)?;
    if !stored.revoked && date(&stored.expires_at)? <= Utc::now() {
        return Err(invalid_grant());
    }
    let grant = Grant {
        user: stored.user,
        email: stored.email,
        scope: stored.scope,
        client: stored.client,
        family: stored.family,
    };
    if refresh_tokens::use_up(&tx, &digest, &now())? {
        let tokens = grant.issue(app, &tx)?;
        tx.commit()?;
        app.rotations.keep(digest, tokens.clone());
        return Ok(tokens);
    }
    if used_just_now(&tx, &digest)? {
        return app.rotations.find(&digest).ok_or_else(invalid_grant);
    }
    // Two parties hold this token, and nothing tells which of them is the client.
    refresh_tokens::revoke_family(&tx, &grant.family)?;
    tx.commit()?;
    Err(invalid_grant())
}

fn used_just_now(tx: &Connection, digest: &str) -> Result<bool> {
    Ok(refresh_tokens::used_at(tx, digest)?
        .and_then(|at| date(&at).ok())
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
    refresh_tokens::revoke_family_of(&*app.db()?, &hash(&request.refresh_token))?;
    Ok(Json(json!({"status": "ok"})))
}
