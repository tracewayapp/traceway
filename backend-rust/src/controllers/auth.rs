//! Signing in with a password, and the registration that creates an account and its organization.

use std::{env, net::IpAddr, sync::Arc};

use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, StatusCode},
    middleware::from_fn,
    routing::{get, post},
};
use serde::Deserialize;

use crate::{
    Connection,
    app::App,
    controllers::{account::Bundle, organizations::FirstProject},
    error::{Error, Result, err, invalid},
    ext,
    middleware::{
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body, ClientIp, Raw, json as parse},
    },
    time::now,
};
use crate::{
    middleware::{auth::Identity, passwords},
    models::credential::Scope,
    repositories::transactional::users,
    services::{
        captcha,
        credentials::{ACCESS_SECONDS, session_token},
        oauth::Grant,
        password, projects, registration,
        sso::cookies::other_cookies,
    },
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/login",
            post(public(login).per_ip(10).body_limit(64 << 10)),
        )
        .route(
            "/api/register",
            post(public(register).per_ip(10).body_limit(64 << 10)),
        )
        .route_layer(from_fn(passwords::required))
        .route("/api/me/login-bundle", get(allow(Role::User, bundle)))
}

fn bundle(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Bundle>> {
    Bundle::read(&*app.read()?, user.id, &base).map(Json)
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Login {
    email: String,
    password: String,
    /// What a program signing in for its user asks for. The dashboard wants a session instead.
    scope: String,
}

fn login(
    State(app): State<Arc<App>>,
    BaseUrl(base): BaseUrl,
    Raw(body): Raw,
) -> Result<Json<Bundle>> {
    let refused = || err(401, "Invalid email or password");
    let input: Login = parse(&body).map_err(|_| refused())?;
    if input.email.is_empty() || input.password.is_empty() {
        return Err(refused());
    }
    let account = users::credentials(&*app.read()?, &input.email)?;
    let (user, _) = match account {
        Some((user, hash)) if password::matches(&input.password, &hash) => (user, hash),
        Some(_) => return Err(refused()),
        None => {
            password::dummy_verify(&input.password);
            return Err(refused());
        }
    };
    let mut bundle = Bundle::read(&*app.read()?, user, &base)?;
    if input.scope.is_empty() {
        bundle.token = session_token(&app, user, &input.email)?;
        return Ok(Json(bundle));
    }
    let scope = Scope::parse(&input.scope).ok_or_else(|| err(400, "Unknown scope"))?;
    let client = match scope {
        Scope::Read => "traceway-cli",
        Scope::Write => "traceway-cli-write",
    };
    let grant = Grant::new(user, input.email, scope, client);
    let tokens = grant.issue(&app, &*app.db()?)?;
    bundle.token = tokens.access_token;
    bundle.refresh_token = Some(tokens.refresh_token);
    bundle.expires_in = Some(ACCESS_SECONDS);
    Ok(Json(bundle))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Register {
    email: String,
    password: String,
    name: String,
    organization_name: String,
    timezone: String,
    #[serde(flatten)]
    project: FirstProject,
    captcha_token: String,
}

fn register(
    State(app): State<Arc<App>>,
    ClientIp(ip): ClientIp,
    BaseUrl(base): BaseUrl,
    headers: HeaderMap,
    Body(input): Body<Register>,
) -> Result<(StatusCode, Json<Bundle>)> {
    let complete = [&input.name, &input.organization_name, &input.timezone]
        .iter()
        .all(|text| !text.is_empty());
    if !complete || !password::is_email(&input.email) {
        return Err(invalid());
    }
    let project = input.project.checked()?;
    check_captcha(&input.captcha_token, ip)?;
    may_register(&*app.read()?, &input.email)?;
    let hash = password::hash(&input.password)?;

    let mut db = app.db()?;
    let tx = db.transaction()?;
    registration::take_turn(&tx)?;
    may_register(&tx, &input.email)?;
    let id =
        users::insert(&tx, &input.email, &input.name, &hash, &now())?.ok_or_else(has_account)?;
    let owner = ext::CreatedUser {
        id,
        email: input.email,
        name: input.name,
    };
    let (user, email) = (owner.id, owner.email.clone());
    let organization = registration::found(
        &tx,
        owner,
        &input.organization_name,
        &input.timezone,
        &other_cookies(&headers),
    )?;
    if let Some((name, framework)) = project {
        projects::create(&tx, organization, name, framework, user)?;
    }
    let mut bundle = Bundle::read(&tx, user, &base)?.with_first_project();
    bundle.token = session_token(&app, user, &email)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(bundle)))
}

fn check_captcha(token: &str, ip: IpAddr) -> Result<()> {
    match env::var("TURNSTILE_SECRET_KEY") {
        Ok(secret) if !secret.is_empty() => captcha::verify(&secret, token, ip),
        _ => Ok(()),
    }
}

fn may_register(db: &Connection, email: &str) -> Result<()> {
    if !registration::may_found(db)? {
        return Err(err(
            409,
            "You already have an Organization registered. Please use login.",
        ));
    }
    if users::exists(db, email)? {
        return Err(has_account());
    }
    Ok(())
}

fn has_account() -> Error {
    err(409, "Email already exists")
}
