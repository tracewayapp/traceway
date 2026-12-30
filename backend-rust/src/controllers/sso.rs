//! Signing in through another provider: the browser is sent there with a state, and comes back with
//! it and a code that tells who signed in.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderMap, HeaderValue, header},
    response::{IntoResponse, Redirect, Response},
    routing::get,
};
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    config::cloud_mode,
    error::{Result, err, internal},
    middleware::{
        endpoint::public,
        extract::{BaseUrl, Query},
    },
    monitoring,
    repositories::transactional::{
        invitations, organizations,
        users::{self, External},
    },
    services::{
        credentials, password, registration,
        sso::{
            pending::{self, Pending},
            provider::{Kind, Profile, Provider},
            setting,
        },
    },
    time::now,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/auth/providers", get(public(list)))
        .route("/api/auth/start/{provider}", get(public(start).per_ip(20)))
        .route(
            "/api/auth/callback/{provider}",
            get(public(callback).per_ip(20)),
        )
}

/// Whether anyone the OIDC provider knows gets an account.
fn creates_users() -> bool {
    setting("OIDC_AUTO_CREATE_USERS") == "true"
}

/// What the sign-in page offers.
fn list(State(app): State<Arc<App>>) -> Json<Value> {
    let label = setting("OIDC_DISPLAY_NAME");
    let labels = if label.is_empty() {
        json!({})
    } else {
        json!({"oidc": label})
    };
    let names: Vec<_> = app
        .providers
        .iter()
        .map(|provider| provider.kind.name())
        .collect();
    Json(json!({
        "providers": names,
        "providerLabels": labels,
        "passwordLoginEnabled": password::enabled(),
    }))
}

fn start(
    State(app): State<Arc<App>>,
    Path(name): Path<String>,
    BaseUrl(base): BaseUrl,
) -> Result<Response> {
    let provider = find(&app, &name).ok_or_else(|| err(400, "Unknown OAuth provider"))?;
    let url = provider.sign_in_url(&base, &credentials::opaque(""));
    let cookie = pending::start(&app, &base, provider.kind, &url)?;
    with_cookie(Redirect::temporary(url.as_str()), &cookie)
}

fn find<'a>(app: &'a App, name: &str) -> Option<&'a Provider> {
    app.providers
        .iter()
        .find(|provider| provider.kind.name() == name)
}

fn with_cookie(redirect: Redirect, cookie: &str) -> Result<Response> {
    let cookie = HeaderValue::from_str(cookie).map_err(internal)?;
    Ok(([(header::SET_COOKIE, cookie)], redirect).into_response())
}

/// Why somebody is back on the sign-in page, which has a text for each.
enum Refusal {
    Failed,
    NoEmail,
    /// An account has this address, and the provider does not say that it is this person's.
    EmailUnverified,
    InviteRequired,
}

impl Refusal {
    fn redirect(self, base: &str) -> Redirect {
        let reason = match self {
            Self::Failed => "oauth_failed",
            Self::NoEmail => "oauth_no_email",
            Self::EmailUnverified => "oauth_email_unverified",
            Self::InviteRequired => "invite_required",
        };
        Redirect::to(&format!("{base}/login?error={reason}"))
    }
}

fn callback(
    State(app): State<Arc<App>>,
    Path(name): Path<String>,
    BaseUrl(base): BaseUrl,
    headers: HeaderMap,
    query: Query,
) -> Result<Response> {
    let target = app.url.as_str();
    let failed = || Refusal::Failed.redirect(target);
    let code = query.text("code");
    let Some(provider) = find(&app, &name).filter(|_| !code.is_empty()) else {
        return Ok(failed().into_response());
    };
    let redirect = match pending::take(&app, &headers, provider.kind, query.text("state"))? {
        Pending::Missing => return Ok(failed().into_response()),
        Pending::Foreign => failed(),
        Pending::Started => complete(&app, provider, &base, target, code)?,
    };
    with_cookie(redirect, &pending::cleared(&base))
}

fn complete(
    app: &App,
    provider: &Provider,
    base: &str,
    target: &str,
    code: &str,
) -> Result<Redirect> {
    let profile = match provider.profile(base, code) {
        Ok(profile) if profile.email.is_empty() => return Ok(Refusal::NoEmail.redirect(target)),
        Ok(profile) => profile,
        Err(error) => {
            let name = provider.kind.name();
            monitoring::log(&format!("Signing in through {name} failed: {error:#}"));
            return Ok(Refusal::Failed.redirect(target));
        }
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    registration::take_turn(&tx)?;
    let user = match account(&tx, provider.kind, &profile)? {
        Ok(user) => user,
        Err(refusal) => return Ok(refusal.redirect(target)),
    };
    let is_member = join(&tx, provider.kind, &profile, user)?;
    let email = users::email(&tx, user)?.ok_or(rusqlite::Error::QueryReturnedNoRows)?;
    let token = credentials::session_token(app, user, &email)?;
    tx.commit()?;
    // The fragment stays in the browser, out of the logs of whatever is in between.
    Ok(Redirect::to(&format!(
        "{target}/auth/callback#token={token}&needsSetup={}",
        !is_member
    )))
}

/// The account that belongs to a profile, which is created when its owner may have one.
fn account(
    tx: &Connection,
    kind: Kind,
    profile: &Profile,
) -> Result<std::result::Result<i64, Refusal>> {
    let known = users::by_external(tx, kind.name(), &profile.subject)?;
    let user = match known {
        Some(user) => user,
        None => match users::by_address(tx, &profile.email)? {
            Some(_) if !profile.email_verified => return Ok(Err(Refusal::EmailUnverified)),
            Some(user) => {
                users::link(tx, user, &external(kind, profile))?;
                user
            }
            None if may_register(tx, kind, profile)? => create(tx, kind, profile)?,
            None => return Ok(Err(Refusal::InviteRequired)),
        },
    };
    if profile.email_verified {
        users::verify_address(tx, user, &profile.email, &now())?;
    }
    Ok(Ok(user))
}

fn external<'a>(kind: Kind, profile: &'a Profile) -> External<'a> {
    External {
        provider: kind.name(),
        subject: &profile.subject,
        avatar: &profile.avatar,
    }
}

/// A new user founds an organization or joins one, and an instance of its own has only one to found.
fn may_register(tx: &Connection, kind: Kind, profile: &Profile) -> Result<bool> {
    if kind == Kind::Oidc && creates_users() || registration::may_found(tx)? {
        return Ok(true);
    }
    Ok(profile.email_verified && invitations::any_open_for(tx, &profile.email, &now())?)
}

fn create(tx: &Connection, kind: Kind, profile: &Profile) -> Result<i64> {
    let external = external(kind, profile);
    let id = users::insert_external(tx, &profile.email, &profile.name, &external, &now())?;
    Ok(id)
}

/// Gives a user the organization and the role their provider says. Returns whether they are in any.
fn join(tx: &Connection, kind: Kind, profile: &Profile, user: i64) -> Result<bool> {
    let is_member = organizations::any_of(tx, user)?;
    if kind != Kind::Oidc {
        return Ok(is_member);
    }
    let role = profile.role();
    if is_member || !creates_users() || cloud_mode() {
        if let Some(role) = role {
            organizations::set_role_in_all(tx, user, role)?;
        }
        return Ok(is_member);
    }
    let organization = organizations::named_or_oldest(tx, profile.organization())?;
    let Some(organization) = organization else {
        return Ok(false);
    };
    let role = role.unwrap_or("user");
    organizations::add_member(tx, organization, user, role, &now())?;
    Ok(true)
}
