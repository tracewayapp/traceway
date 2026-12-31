//! What the OAuth server gives out: a short access token and the refresh token to get the next with.

use std::{
    collections::HashMap,
    sync::Mutex,
    time::{Duration, Instant},
};

use chrono::{TimeDelta, Utc};
use serde::Serialize;
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    error::Result,
    models::{credential::Scope, organization::Reach},
    repositories::transactional::{
        organizations,
        refresh_tokens::{self, NewRefreshToken},
        users,
    },
    services::credentials::{ACCESS_SECONDS, hash, opaque, sign_token},
    time::{now, stamp},
    unwind::Lock,
};

const REFRESH_DAYS: i64 = 90;
/// How long the client that lost the answer to a refresh may ask for it again.
pub const GRACE: Duration = Duration::from_secs(30);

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
    pub user: i64,
    pub email: String,
    pub scope: Scope,
    pub client: String,
    pub family: String,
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
        let new = NewRefreshToken {
            hash: &hash(&refresh_token),
            family: &self.family,
            user: self.user,
            client: &self.client,
            scope: self.scope,
            expires_at: &stamp(Utc::now() + TimeDelta::days(REFRESH_DAYS)),
        };
        refresh_tokens::insert(db, &new, &now())?;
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

/// The answers to the refreshes of the last moments, by the hash of the token they used up.
#[derive(Default)]
pub struct Rotations(Mutex<HashMap<String, (Instant, TokenSet)>>);

impl Rotations {
    pub fn keep(&self, digest: String, tokens: TokenSet) {
        let mut answers = self.0.guard();
        answers.retain(|_, (at, _)| at.elapsed() < GRACE);
        answers.insert(digest, (Instant::now(), tokens));
    }

    pub fn find(&self, digest: &str) -> Option<TokenSet> {
        let answers = self.0.guard();
        let (at, tokens) = answers.get(digest)?;
        (at.elapsed() < GRACE).then(|| tokens.clone())
    }
}

/// Whose access a consent page is about to hand over, and to what.
#[derive(Serialize)]
pub struct Grantee {
    name: String,
    email: String,
    organizations: Vec<Reach>,
}

impl Grantee {
    pub fn read(db: &Connection, user: i64) -> Result<Self> {
        let (name, email) = users::name_and_email(db, user)?;
        let organizations = organizations::reach(db, user)?;
        Ok(Self {
            name,
            email,
            organizations,
        })
    }
}
