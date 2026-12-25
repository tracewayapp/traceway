//! Invitations to an organization. One is accepted through the link in its message, or by the account
//! that is known to own the address it was sent to.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get, post},
};
use chrono::{TimeDelta, Utc};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    controllers::account::Bundle,
    error::{Error, Result, err, invalid},
    ext,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body},
    },
    models::{invitation::Invitation, organization::OrgRole, user::Address},
    repositories::transactional::{
        invitations::{self, NewInvitation},
        organizations, users,
    },
    services::{credentials, mail, password, registration},
    time::{now, stamp},
};

const LIFETIME: TimeDelta = TimeDelta::days(7);
const MAX_MEMBERS: i64 = 10;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/organizations/{organizationId}/invitations",
            get(allow(Role::Admin, list)).post(allow(Role::Admin, invite)),
        )
        .route(
            "/api/organizations/{organizationId}/invitations/{id}",
            delete(allow(Role::Admin, revoke)),
        )
        .route("/api/invitations/{token}", get(public(show).per_ip(30)))
        .route(
            "/api/invitations/{token}/accept",
            post(public(sign_up).per_ip(10).body_limit(64 << 10)),
        )
        .route(
            "/api/invitations/{token}/accept-existing",
            post(allow(Role::User, join_by_link)),
        )
        .route("/api/me/invitations", get(allow(Role::User, own)))
        .route(
            "/api/me/invitations/{id}/accept",
            post(allow(Role::User, join)),
        )
}

fn by_token(db: &Connection, token: &str) -> Result<Invitation> {
    invitations::by_token(db, token)?
        .ok_or_else(not_found)?
        .open()
}

fn accept(tx: &Connection, invitation: &Invitation, user: i64) -> Result<()> {
    organizations::lock(tx, invitation.organization_id)?;
    if organizations::role(tx, invitation.organization_id, user)?.is_some() {
        return Err(err(409, "You are already a member of this organization"));
    }
    // It can be revoked in the meantime, and then only one of the two may succeed.
    if !invitations::accept(tx, invitation.id, &now())? {
        return Err(err(410, "Invitation has already been used or revoked"));
    }
    organizations::add_invited(
        tx,
        invitation.organization_id,
        user,
        invitation.role,
        &now(),
    )?;
    Ok(())
}

fn not_found() -> Error {
    err(404, "Invitation not found")
}

fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
) -> Result<Json<Vec<Invitation>>> {
    Ok(Json(invitations::pending(&*app.read()?, organization)?))
}

#[derive(Deserialize)]
struct Invite {
    email: String,
    role: OrgRole,
}

fn invite(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(organization): Path<i64>,
    Body(Invite { email, role }): Body<Invite>,
) -> Result<(StatusCode, Json<Value>)> {
    if !password::is_email(&email) || role == OrgRole::Owner {
        return Err(invalid());
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, organization)?;
    check_invitable(&tx, organization, &email)?;
    ext::limit_member(&tx, organization)?;
    let token = Uuid::new_v4().to_string();
    let new = NewInvitation {
        organization,
        email: &email,
        role,
        token: &token,
        invited_by: user.id,
        expires_at: &stamp(Utc::now() + LIFETIME),
    };
    invitations::insert(&tx, &new, &now())?;
    let (name, inviter) = organizations::names(&tx, organization, user.id)?;
    tx.commit()?;
    mail::send_later(
        &email,
        json!({
            "Subject": format!("You've been invited to join {name} on Traceway"),
            "Body": format!("{inviter} has invited you to join {name} on Traceway. This invitation expires in 7 days."),
            "URL": format!("/accept-invitation?token={token}"),
            "Email": {"Template": "invitation", "OrgName": name, "InviterName": inviter},
        }),
    );
    let sent = json!({"message": "Invitation sent"});
    Ok((StatusCode::CREATED, Json(sent)))
}

fn check_invitable(db: &Connection, organization: i64, email: &str) -> Result<()> {
    if organizations::has_address(db, organization, email)? {
        return Err(err(409, "User is already a member of this organization"));
    }
    if invitations::is_pending(db, organization, email)? {
        return Err(err(409, "User already has a pending invitation"));
    }
    if organizations::places_taken(db, organization)? >= MAX_MEMBERS {
        return Err(err(
            409,
            "Organization has reached the maximum number of members",
        ));
    }
    Ok(())
}

fn revoke(
    State(app): State<Arc<App>>,
    Path((organization, id)): Path<(i64, i64)>,
) -> Result<Json<Value>> {
    let db = app.db()?;
    let owner = invitations::organization(&db, id)?.ok_or_else(not_found)?;
    if owner != organization {
        return Err(err(403, "Access denied"));
    }
    if !invitations::delete_pending(&db, id)? {
        return Err(err(
            409,
            "The invitation has already been accepted. Remove the member instead.",
        ));
    }
    Ok(Json(json!({"message": "Invitation revoked"})))
}

/// What the page behind the link in the message shows.
fn show(State(app): State<Arc<App>>, Path(token): Path<String>) -> Result<Json<Value>> {
    let db = app.read()?;
    let invitation = by_token(&db, &token)?;
    Ok(Json(json!({
        "email": invitation.email,
        "organizationName": invitation.organization_name,
        "inviterName": invitation.inviter_name,
        "existsAsUser": users::exists(&db, &invitation.email)?,
        "role": invitation.role,
    })))
}

#[derive(Deserialize)]
struct SignUp {
    name: String,
    password: String,
}

/// Creates the account an invitation is for. Having the link proves whose address it is.
fn sign_up(
    State(app): State<Arc<App>>,
    Path(token): Path<String>,
    BaseUrl(base): BaseUrl,
    Body(input): Body<SignUp>,
) -> Result<(StatusCode, Json<Bundle>)> {
    if input.name.is_empty() {
        return Err(invalid());
    }
    let has_account = || {
        err(
            409,
            "User already exists. Please log in and accept the invitation.",
        )
    };
    let check = |db: &Connection| {
        let invitation = by_token(db, &token)?;
        if users::exists(db, &invitation.email)? {
            return Err(has_account());
        }
        Ok(invitation)
    };
    check(&*app.read()?)?;
    let hash = password::hash(&input.password)?;

    let mut db = app.db()?;
    let tx = db.transaction()?;
    let invitation = check(&tx)?;
    let user = users::insert_verified(&tx, &invitation.email, &input.name, &hash, &now())?
        .ok_or_else(has_account)?;
    accept(&tx, &invitation, user)?;
    let mut bundle = Bundle::read(&tx, user, &base)?;
    bundle.token = credentials::session_token(&app, user, &invitation.email)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(bundle)))
}

fn address(db: &Connection, user: i64) -> Result<Address> {
    users::address(db, user)?.ok_or_else(|| err(401, ""))
}

fn join_by_link(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(token): Path<String>,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let address = address(&tx, user.id)?;
    let invitation = by_token(&tx, &token)?;
    if !invitation.is_for(&address.email) {
        return Err(err(
            403,
            "This invitation was sent to a different email address. Please log in before trying to Accept the invitation.",
        ));
    }
    accept(&tx, &invitation, user.id)?;
    let bundle = Bundle::read(&tx, user.id, &base)?;
    tx.commit()?;
    Ok(Json(json!({
        "message": "You have joined the organization",
        "projects": bundle.projects,
    })))
}

/// The invitations waiting for somebody who signed in without following a link. Whoever only claims
/// an address is not told what was sent to it.
fn own(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Value>> {
    let db = app.read()?;
    let address = address(&db, user.id)?;
    let invitations: Vec<Value> = if address.verified {
        let open = invitations::open_for(&db, &address.email, &now())?.into_iter();
        open.map(|invitation| {
            json!({
                "id": invitation.id,
                "organizationId": invitation.organization_id,
                "organizationName": invitation.organization_name,
                "inviterName": invitation.inviter_name,
                "role": invitation.role,
                "expiresAt": invitation.expires_at,
                "createdAt": invitation.created_at,
            })
        })
        .collect()
    } else {
        vec![]
    };
    Ok(Json(json!({
        "invitations": invitations,
        "canCreateOrganization": registration::may_found(&db)?,
    })))
}

fn join(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let address = address(&tx, user.id)?;
    let invitation = invitations::find(&tx, id)?
        .filter(|invitation| address.verified && invitation.is_for(&address.email))
        .ok_or_else(not_found)?
        .open()?;
    accept(&tx, &invitation, user.id)?;
    let bundle = Bundle::read(&tx, user.id, &base)?;
    tx.commit()?;
    Ok(Json(json!({
        "organizationId": invitation.organization_id,
        "organizations": bundle.organizations,
        "projects": bundle.projects,
    })))
}
