//! Signing in through another provider: the browser is sent there with a state, and comes back with
//! it and a code that tells who signed in.

use std::{env, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderMap, HeaderValue, header},
    response::{IntoResponse, Redirect, Response},
    routing::get,
};
use rusqlite::{OptionalExtension, params};
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    config::cloud_mode,
    controllers::organizations,
    error::{Result, err, internal},
    middleware::{
        auth,
        endpoint::public,
        extract::{BaseUrl, Query, text},
    },
    monitoring,
    services::password,
    time::now,
};

use crate::services::sso::pending::Pending;
use crate::services::sso::provider::{Kind, Profile};
pub use crate::services::sso::provider::{Provider, providers};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/auth/providers", get(public(list)))
        .route("/api/auth/start/{provider}", get(public(start).per_ip(20)))
        .route(
            "/api/auth/callback/{provider}",
            get(public(callback).per_ip(20)),
        )
}

pub fn setting(name: &str) -> String {
    env::var(name).unwrap_or_default()
}

/// Whether anyone the OIDC provider knows gets an account.
fn creates_users() -> bool {
    setting("OIDC_AUTO_CREATE_USERS") == "true"
}

pub fn cookies(headers: &HeaderMap) -> impl Iterator<Item = (&str, &str)> {
    text(headers, header::COOKIE)
        .split(';')
        .filter_map(|cookie| cookie.trim().split_once('='))
}

/// The cookies of a request, without the one of a sign-in that was started and not finished.
pub fn other_cookies(headers: &HeaderMap) -> String {
    let others =
        cookies(headers).filter(|(name, _)| *name != crate::services::sso::pending::COOKIE);
    others
        .map(|(name, value)| format!("{name}={value}"))
        .collect::<Vec<_>>()
        .join("; ")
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
    let url = provider.sign_in_url(&base, &auth::opaque(""));
    let cookie = crate::services::sso::pending::start(&app, &base, provider.kind, &url)?;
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
    InviteRequired,
}

impl Refusal {
    fn redirect(self, base: &str) -> Redirect {
        let reason = match self {
            Self::Failed => "oauth_failed",
            Self::NoEmail => "oauth_no_email",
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
    let failed = || Refusal::Failed.redirect(&base);
    let code = query.text("code");
    let Some(provider) = find(&app, &name).filter(|_| !code.is_empty()) else {
        return Ok(failed().into_response());
    };
    let redirect = match crate::services::sso::pending::take(
        &app,
        &headers,
        provider.kind,
        query.text("state"),
    )? {
        Pending::Missing => return Ok(failed().into_response()),
        Pending::Foreign => failed(),
        Pending::Started => complete(&app, provider, &base, code)?,
    };
    with_cookie(redirect, &crate::services::sso::pending::cleared(&base))
}

fn complete(app: &App, provider: &Provider, base: &str, code: &str) -> Result<Redirect> {
    let profile = match provider.profile(base, code) {
        Ok(profile) if profile.email.is_empty() => return Ok(Refusal::NoEmail.redirect(base)),
        Ok(profile) => profile,
        Err(error) => {
            let name = provider.kind.name();
            monitoring::log(&format!("Signing in through {name} failed: {error:#}"));
            return Ok(Refusal::Failed.redirect(base));
        }
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let Some(user) = account(&tx, provider.kind, &profile)? else {
        return Ok(Refusal::InviteRequired.redirect(base));
    };
    let is_member = join(&tx, provider.kind, &profile, user)?;
    let email: String = tx.query_row("SELECT email FROM users WHERE id=?", [user], |row| {
        row.get(0)
    })?;
    let token = auth::session_token(app, user, &email)?;
    tx.commit()?;
    // The fragment stays in the browser, out of the logs of whatever is in between.
    Ok(Redirect::to(&format!(
        "{base}/auth/callback#token={token}&needsSetup={}",
        !is_member
    )))
}

/// The account that belongs to a profile, which is created when its owner may have one.
fn account(tx: &Connection, kind: Kind, profile: &Profile) -> Result<Option<i64>> {
    let known = tx
        .query_row(
            "SELECT id FROM users WHERE oauth_provider=? AND oauth_user_id=?",
            [kind.name(), &profile.subject],
            |row| row.get(0),
        )
        .optional()?;
    let user = match known {
        Some(user) => user,
        None => match link(tx, kind, profile)? {
            Some(user) => user,
            None if may_register(tx, kind, profile)? => create(tx, kind, profile)?,
            None => return Ok(None),
        },
    };
    if profile.email_verified {
        // Whoever set a password may not be who owns the address.
        tx.execute(
            "UPDATE users SET email_verified_at=?
             WHERE id=? AND password='' AND lower(email)=lower(?) AND email_verified_at IS NULL",
            params![now(), user, profile.email],
        )?;
    }
    Ok(Some(user))
}

/// Finds the account with the address of a profile, which signs in through the provider from now on.
fn link(tx: &Connection, kind: Kind, profile: &Profile) -> Result<Option<i64>> {
    let user: Option<i64> = tx
        .query_row(
            "SELECT id FROM users WHERE lower(email)=lower(?)",
            [&profile.email],
            |row| row.get(0),
        )
        .optional()?;
    if let Some(user) = user {
        tx.execute(
            "UPDATE users SET oauth_provider=?,oauth_user_id=?,avatar_url=? WHERE id=?",
            params![kind.name(), profile.subject, profile.avatar, user],
        )?;
    }
    Ok(user)
}

/// A new user founds an organization or joins one, and an instance of its own has only one to found.
fn may_register(tx: &Connection, kind: Kind, profile: &Profile) -> Result<bool> {
    if kind == Kind::Oidc && creates_users() || organizations::may_found(tx)? {
        return Ok(true);
    }
    Ok(profile.email_verified
        && tx
            .prepare(
                "SELECT 1 FROM invitations
                 WHERE lower(email)=lower(?) AND status='pending' AND expires_at>?",
            )?
            .exists(params![profile.email, now()])?)
}

fn create(tx: &Connection, kind: Kind, profile: &Profile) -> Result<i64> {
    tx.execute(
        "INSERT INTO users(email,name,password,oauth_provider,oauth_user_id,avatar_url,created_at)
         VALUES(?,?,'',?,?,?,?)",
        params![
            profile.email,
            profile.name,
            kind.name(),
            profile.subject,
            profile.avatar,
            now()
        ],
    )?;
    Ok(tx.last_insert_rowid())
}

/// Gives a user the organization and the role their provider says. Returns whether they are in any.
fn join(tx: &Connection, kind: Kind, profile: &Profile, user: i64) -> Result<bool> {
    let is_member = tx
        .prepare("SELECT 1 FROM organization_users WHERE user_id=?")?
        .exists([user])?;
    if kind != Kind::Oidc {
        return Ok(is_member);
    }
    let role = profile.role();
    if is_member || !creates_users() || cloud_mode() {
        if let Some(role) = role {
            tx.execute(
                "UPDATE organization_users SET role=? WHERE user_id=? AND role!='owner'",
                params![role, user],
            )?;
        }
        return Ok(is_member);
    }
    let organization: Option<i64> = tx
        .query_row(
            "SELECT id FROM organizations ORDER BY CASE WHEN name=? THEN 0 ELSE 1 END,id LIMIT 1",
            [profile.organization()],
            |row| row.get(0),
        )
        .optional()?;
    let Some(organization) = organization else {
        return Ok(false);
    };
    tx.execute(
        "INSERT INTO organization_users(user_id,organization_id,role,created_at) VALUES(?,?,?,?)",
        params![user, organization, role.unwrap_or("user"), now()],
    )?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::sso::pending;

    #[test]
    fn a_pending_sign_in_is_not_among_the_other_cookies() {
        let mut headers = HeaderMap::new();
        assert_eq!(other_cookies(&headers), "");
        let sent = format!("a=1; {}=secret==;b=x=y", pending::COOKIE);
        headers.insert(header::COOKIE, sent.parse().unwrap());
        assert_eq!(other_cookies(&headers), "a=1; b=x=y");
        assert!(cookies(&headers).any(|cookie| cookie == (pending::COOKIE, "secret==")));
    }
}
