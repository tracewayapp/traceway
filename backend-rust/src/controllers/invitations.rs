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
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection, Row,
    app::App,
    controllers::{account::Bundle, password_reset},
    error::{Error, Result, err, invalid},
    ext,
    middleware::{
        auth::{self, Identity},
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Body},
    },
    models::organization::OrgRole,
    repositories::transactional::organizations,
    services::{password, registration},
    time::{date, display_date, now, stamp},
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

/// An invitation as the managers of the organization see it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Invitation {
    id: i64,
    organization_id: i64,
    email: String,
    role: OrgRole,
    invited_by: i64,
    inviter_name: String,
    status: String,
    expires_at: String,
    created_at: String,
    #[serde(skip)]
    organization_name: String,
}

impl Invitation {
    const SELECT: &str = "SELECT i.id,i.organization_id,i.email,i.role,i.invited_by,i.status,
            i.expires_at,i.created_at,u.name,o.name
        FROM invitations i JOIN users u ON u.id=i.invited_by
        JOIN organizations o ON o.id=i.organization_id";

    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get(0)?,
            organization_id: row.get(1)?,
            email: row.get(2)?,
            role: row.get(3)?,
            invited_by: row.get(4)?,
            status: row.get(5)?,
            expires_at: display_date(row.get(6)?),
            created_at: display_date(row.get(7)?),
            inviter_name: row.get(8)?,
            organization_name: row.get(9)?,
        })
    }

    pub fn pending(db: &Connection, organization: i64) -> Result<Vec<Self>> {
        let invitations = db
            .prepare(&format!(
                "{} WHERE i.organization_id=? AND i.status='pending' ORDER BY i.created_at DESC",
                Self::SELECT
            ))?
            .query_map([organization], Self::read)?
            .collect::<rusqlite::Result<_>>()?;
        Ok(invitations)
    }

    fn by_token(db: &Connection, token: &str) -> Result<Self> {
        db.query_row(
            &format!("{} WHERE i.token=?", Self::SELECT),
            [token],
            Self::read,
        )
        .optional()?
        .ok_or_else(not_found)?
        .open()
    }

    fn by_id(db: &Connection, id: i64) -> Result<Option<Self>> {
        Ok(db
            .query_row(&format!("{} WHERE i.id=?", Self::SELECT), [id], Self::read)
            .optional()?)
    }

    /// The invitation, if it can still be accepted.
    fn open(self) -> Result<Self> {
        if self.status != "pending" {
            return Err(err(410, "Invitation has already been used or expired"));
        }
        if date(&self.expires_at)? <= Utc::now() {
            return Err(err(410, "Invitation has expired"));
        }
        Ok(self)
    }

    fn is_for(&self, email: &str) -> bool {
        self.email.eq_ignore_ascii_case(email)
    }

    fn accept(&self, tx: &Connection, user: i64) -> Result<()> {
        if organizations::role(tx, self.organization_id, user)?.is_some() {
            return Err(err(409, "You are already a member of this organization"));
        }
        // It can be revoked in the meantime, and then only one of the two may succeed.
        let accepted = tx.execute(
            "UPDATE invitations SET status='accepted',accepted_at=? WHERE id=? AND status='pending'",
            params![now(), self.id],
        )?;
        if accepted != 1 {
            return Err(err(410, "Invitation has already been used or revoked"));
        }
        tx.execute(
            "INSERT INTO organization_users(organization_id,user_id,role,created_at)
             VALUES(?,?,?,?)",
            params![self.organization_id, user, self.role, now()],
        )?;
        Ok(())
    }
}

fn not_found() -> Error {
    err(404, "Invitation not found")
}

fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
) -> Result<Json<Vec<Invitation>>> {
    Invitation::pending(&*app.read()?, organization).map(Json)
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
    check_invitable(&tx, organization, &email)?;
    ext::limit_member(&tx, organization)?;
    let token = Uuid::new_v4().to_string();
    tx.execute(
        "INSERT INTO invitations(organization_id,email,role,token,invited_by,status,expires_at,
            created_at)
         VALUES(?,?,?,?,?,'pending',?,?)",
        params![
            organization,
            email,
            role,
            token,
            user.id,
            stamp(Utc::now() + LIFETIME),
            now()
        ],
    )?;
    let (name, inviter): (String, String) = tx.query_row(
        "SELECT o.name,u.name FROM organizations o JOIN users u ON u.id=? WHERE o.id=?",
        [user.id, organization],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )?;
    tx.commit()?;
    password_reset::deliver(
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
    if db
        .prepare(
            "SELECT 1 FROM organization_users m JOIN users u ON m.user_id=u.id
             WHERE m.organization_id=? AND lower(u.email)=lower(?)",
        )?
        .exists(params![organization, email])?
    {
        return Err(err(409, "User is already a member of this organization"));
    }
    if db
        .prepare(
            "SELECT 1 FROM invitations WHERE organization_id=? AND email=? AND status='pending'",
        )?
        .exists(params![organization, email])?
    {
        return Err(err(409, "User already has a pending invitation"));
    }
    let taken: i64 = db.query_row(
        "SELECT (SELECT count(*) FROM organization_users WHERE organization_id=?)
            +(SELECT count(*) FROM invitations WHERE organization_id=? AND status='pending')",
        [organization, organization],
        |row| row.get(0),
    )?;
    if taken >= MAX_MEMBERS {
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
    let owner: i64 = db
        .query_row(
            "SELECT organization_id FROM invitations WHERE id=?",
            [id],
            |row| row.get(0),
        )
        .optional()?
        .ok_or_else(not_found)?;
    if owner != organization {
        return Err(err(403, "Access denied"));
    }
    let revoked = db.execute(
        "DELETE FROM invitations WHERE id=? AND status='pending'",
        [id],
    )?;
    if revoked == 0 {
        return Err(err(
            409,
            "The invitation has already been accepted. Remove the member instead.",
        ));
    }
    Ok(Json(json!({"message": "Invitation revoked"})))
}

fn has_account(db: &Connection, email: &str) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM users WHERE email=?")?
        .exists([email])?)
}

/// What the page behind the link in the message shows.
fn show(State(app): State<Arc<App>>, Path(token): Path<String>) -> Result<Json<Value>> {
    let db = app.read()?;
    let invitation = Invitation::by_token(&db, &token)?;
    Ok(Json(json!({
        "email": invitation.email,
        "organizationName": invitation.organization_name,
        "inviterName": invitation.inviter_name,
        "existsAsUser": has_account(&db, &invitation.email)?,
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
    let check = |db: &Connection| {
        let invitation = Invitation::by_token(db, &token)?;
        if has_account(db, &invitation.email)? {
            return Err(err(
                409,
                "User already exists. Please log in and accept the invitation.",
            ));
        }
        Ok(invitation)
    };
    check(&*app.read()?)?;
    let hash = password::hash(&input.password)?;

    let mut db = app.db()?;
    let tx = db.transaction()?;
    let invitation = check(&tx)?;
    let user = tx.query_row(
        "INSERT INTO users(name,email,password,created_at,email_verified_at) VALUES(?,?,?,?,?)
         RETURNING id",
        params![input.name, invitation.email, hash, now(), now()],
        |row| row.get(0),
    )?;
    invitation.accept(&tx, user)?;
    let mut bundle = Bundle::read(&tx, user, &base)?;
    bundle.token = auth::session_token(&app, user, &invitation.email)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(bundle)))
}

/// The address of an account, and whether its owner is known to own it.
struct Address {
    email: String,
    verified: bool,
}

impl Address {
    fn of(db: &Connection, user: i64) -> Result<Self> {
        db.query_row(
            "SELECT email,email_verified_at IS NOT NULL FROM users WHERE id=?",
            [user],
            |row| {
                Ok(Self {
                    email: row.get(0)?,
                    verified: row.get(1)?,
                })
            },
        )
        .optional()?
        .ok_or_else(|| err(401, ""))
    }
}

fn join_by_link(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(token): Path<String>,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let address = Address::of(&tx, user.id)?;
    let invitation = Invitation::by_token(&tx, &token)?;
    if !invitation.is_for(&address.email) {
        return Err(err(
            403,
            "This invitation was sent to a different email address. Please log in before trying to Accept the invitation.",
        ));
    }
    invitation.accept(&tx, user.id)?;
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
    let address = Address::of(&db, user.id)?;
    let invitations: Vec<Value> = if address.verified {
        db.prepare(&format!(
            "{} WHERE lower(i.email)=lower(?) AND i.status='pending' AND i.expires_at>?
             ORDER BY i.created_at DESC",
            Invitation::SELECT
        ))?
        .query_map(params![address.email, now()], |row| {
            let invitation = Invitation::read(row)?;
            Ok(json!({
                "id": invitation.id,
                "organizationId": invitation.organization_id,
                "organizationName": invitation.organization_name,
                "inviterName": invitation.inviter_name,
                "role": invitation.role,
                "expiresAt": invitation.expires_at,
                "createdAt": invitation.created_at,
            }))
        })?
        .collect::<rusqlite::Result<_>>()?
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
    let address = Address::of(&tx, user.id)?;
    let invitation = Invitation::by_id(&tx, id)?
        .filter(|invitation| address.verified && invitation.is_for(&address.email))
        .ok_or_else(not_found)?
        .open()?;
    invitation.accept(&tx, user.id)?;
    let bundle = Bundle::read(&tx, user.id, &base)?;
    tx.commit()?;
    Ok(Json(json!({
        "organizationId": invitation.organization_id,
        "organizations": bundle.organizations,
        "projects": bundle.projects,
    })))
}
