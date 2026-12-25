//! Making credentials and reading them back. Whether one lets a request in is up to `middleware::auth`.

use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use chrono::Utc;
use jsonwebtoken::{DecodingKey, EncodingKey, Header, Validation, decode, encode};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, internal},
};

const SESSION_SECONDS: i64 = 7 * 86400;
pub const ACCESS_SECONDS: i64 = 900;

/// What a session or an access token says of its owner.
#[derive(Serialize, Deserialize)]
pub struct Claims {
    #[serde(rename = "userId")]
    pub id: i64,
    pub email: String,
    pub exp: i64,
    pub iat: i64,
    nbf: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub scope: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub cid: String,
}

/// A new random credential, recognizable by its prefix.
pub fn opaque(prefix: &str) -> String {
    let random = [*Uuid::new_v4().as_bytes(), *Uuid::new_v4().as_bytes()].concat();
    format!("{prefix}{}", URL_SAFE_NO_PAD.encode(random))
}

/// What is stored of a credential.
pub fn hash(credential: &str) -> String {
    hex::encode(Sha256::digest(credential))
}

/// What a token says, if this server signed it and it is valid now.
pub fn claims(app: &App, token: &str) -> Option<Claims> {
    let mut validation = Validation::default();
    validation.leeway = 0;
    validation.validate_nbf = true;
    let key = DecodingKey::from_secret(app.secret.as_bytes());
    let claims = decode::<Claims>(token, &key, &validation).ok()?.claims;
    (claims.exp > Utc::now().timestamp() && claims.id > 0).then_some(claims)
}

pub fn sign_token(
    app: &App,
    id: i64,
    email: &str,
    scope: &str,
    cid: &str,
    ttl: i64,
) -> Result<String> {
    let at = Utc::now().timestamp();
    let claims = Claims {
        id,
        email: email.into(),
        scope: scope.into(),
        cid: cid.into(),
        iat: at,
        nbf: at,
        exp: at + ttl,
    };
    let key = EncodingKey::from_secret(app.secret.as_bytes());
    encode(&Header::default(), &claims, &key).map_err(internal)
}

/// A dashboard session.
pub fn session_token(app: &App, user: i64, email: &str) -> Result<String> {
    sign_token(app, user, email, "", "", SESSION_SECONDS)
}
