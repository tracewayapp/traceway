//! Who sent a request, and whether it may do what it asks for.

use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use chrono::Utc;
use jsonwebtoken::{DecodingKey, EncodingKey, Header, Validation, decode, encode};
use rusqlite::{
    OptionalExtension, ToSql, params,
    types::{FromSql, FromSqlError, FromSqlResult, ToSqlOutput, ValueRef},
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::models::project::Project;
use crate::{
    app::App,
    error::{Result, err, internal},
    middleware::endpoint::{Access, Agent, Role, Target},
    monitoring,
    repositories::transactional::organizations,
    services::project_access,
    time::now,
};

pub use crate::services::captcha::verify as verify_captcha;
pub use crate::services::token_usage::start_touches;

const SESSION_SECONDS: i64 = 7 * 86400;
pub const ACCESS_SECONDS: i64 = 900;

/// What an agent's credential may do.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Serialize)]
pub enum Scope {
    #[serde(rename = "traceway:read")]
    Read,
    #[serde(rename = "traceway:write")]
    Write,
}

impl Scope {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Read => "traceway:read",
            Self::Write => "traceway:write",
        }
    }

    pub fn parse(name: &str) -> Option<Self> {
        [Self::Read, Self::Write]
            .into_iter()
            .find(|scope| scope.as_str() == name)
    }
}

impl FromSql for Scope {
    fn column_result(value: ValueRef<'_>) -> FromSqlResult<Self> {
        let name = value.as_str()?;
        Self::parse(name)
            .ok_or_else(|| FromSqlError::Other(format!("unknown scope {name:?}").into()))
    }
}

impl ToSql for Scope {
    fn to_sql(&self) -> rusqlite::Result<ToSqlOutput<'_>> {
        Ok(self.as_str().into())
    }
}

#[derive(Serialize, Deserialize)]
struct Claims {
    #[serde(rename = "userId")]
    id: i64,
    email: String,
    exp: i64,
    iat: i64,
    nbf: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    scope: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    cid: String,
}

/// Whose credential came with a request.
#[derive(Clone)]
pub struct Identity {
    pub id: i64,
    pub email: String,
    /// `session`, `pat` or `oauth`.
    pub kind: &'static str,
    /// The id of the personal access token, or the OAuth client.
    pub reference: String,
    /// Empty for a dashboard session.
    pub scope: String,
}

impl Identity {
    /// Whether this is anything but a dashboard session.
    pub fn is_agent(&self) -> bool {
        self.kind != "session"
    }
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

pub fn identity(app: &App, token: &str) -> Result<Identity> {
    if token.starts_with("twp_") || token.starts_with("tww_") {
        personal(app, token)
    } else {
        signed(app, token)
    }
}

fn personal(app: &App, token: &str) -> Result<Identity> {
    let found = app
        .read()?
        .query_row(
            "SELECT p.user_id,u.email,p.id,p.scope,p.last_used_at
             FROM personal_access_tokens p JOIN users u ON u.id=p.user_id
             WHERE p.token_hash=? AND p.revoked=false AND (p.expires_at IS NULL OR p.expires_at>?)",
            params![hash(token), now()],
            |row| {
                let identity = Identity {
                    id: row.get(0)?,
                    email: row.get(1)?,
                    kind: "pat",
                    reference: row.get(2)?,
                    scope: row.get(3)?,
                };
                Ok((identity, row.get::<_, Option<String>>(4)?))
            },
        )
        .optional()?;
    let (identity, last_used) = found.ok_or_else(|| err(401, ""))?;
    crate::services::token_usage::touch(&identity.reference, last_used.as_deref());
    Ok(identity)
}

fn signed(app: &App, token: &str) -> Result<Identity> {
    let mut validation = Validation::default();
    validation.leeway = 0;
    validation.validate_nbf = true;
    let key = DecodingKey::from_secret(app.secret.as_bytes());
    let claims = decode::<Claims>(token, &key, &validation)
        .map_err(|_| err(401, ""))?
        .claims;
    if claims.exp <= Utc::now().timestamp() || claims.id <= 0 {
        return Err(err(401, ""));
    }
    // Access tokens did not always name their scope, and a session lives longer than they do.
    let access = claims.exp.saturating_sub(claims.iat) <= 3600;
    let (kind, scope) = match claims.scope {
        scope if !scope.is_empty() => ("oauth", scope),
        _ if access => ("oauth", Scope::Read.as_str().to_owned()),
        _ => ("session", String::new()),
    };
    Ok(Identity {
        id: claims.id,
        email: claims.email,
        kind,
        reference: claims.cid,
        scope,
    })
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

pub const AGENT_FORBIDDEN: &str = "This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard.";
pub const AGENT_WRITES_OFF: &str = "Agent write access is turned off for this organization. An organization admin can turn it on in Settings > Agent Access.";
pub const OTHER_ORGANIZATION: &str =
    "projectId must belong to the organization in the request path";
pub const SCOPE_REQUIRED: &str = "This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write.";

/// An admitted caller.
#[derive(Clone)]
pub struct Session {
    pub user: Identity,
    pub project: Option<Project>,
    /// The caller is an agent that may change something, which its organization can look up.
    pub agent_write: bool,
}

/// Decides whether `token` may do what `target` asks for.
pub fn admit(app: &App, token: &str, target: &Target, access: Access) -> Result<Session> {
    let user = identity(app, token)?;
    let agent = user.is_agent();
    let agent_write = agent && access.agent == Agent::Write;
    if agent && access.agent == Agent::Forbidden {
        return Err(err(403, AGENT_FORBIDDEN));
    }
    if agent_write && user.scope != Scope::Write.as_str() {
        return Err(err(403, SCOPE_REQUIRED));
    }
    let project = target.project.as_deref();
    let project = if agent_write {
        let project = project_access::find(app, project, user.id);
        Some(project.map_err(|error| match error.status() {
            403 => err(403, "You do not have access to this project"),
            _ => error,
        })?)
    } else if matches!(access.role, Role::Project | Role::ProjectWriter) {
        Some(project_access::find(app, project, user.id)?)
    } else {
        None
    };
    let session = Session {
        user,
        project,
        agent_write,
    };
    if let Err(refused) = check(app, &session, target, access.role) {
        if agent_write {
            record_agent_write(app, &session, target, refused.status());
        }
        return Err(refused);
    }
    Ok(session)
}

fn check(app: &App, session: &Session, target: &Target, role: Role) -> Result<()> {
    let organization = || {
        let id = target.organization.as_deref().unwrap_or_default();
        id.parse::<i64>()
            .map_err(|_| err(400, "Invalid organization ID"))
    };
    if session.agent_write
        && let Some(project) = &session.project
    {
        if target.organization.is_some() && organization().ok() != Some(project.org) {
            return Err(err(403, OTHER_ORGANIZATION));
        }
        let enabled = app.read()?.query_row(
            "SELECT agent_write_enabled FROM organizations WHERE id=?",
            [project.org],
            |r| r.get::<_, bool>(0),
        )?;
        if !enabled {
            return Err(err(403, AGENT_WRITES_OFF));
        }
    }
    match role {
        Role::User | Role::Project => Ok(()),
        Role::ProjectWriter if session.project.as_ref().is_some_and(|p| p.readonly) => {
            Err(err(403, READONLY))
        }
        Role::ProjectWriter => Ok(()),
        Role::Member | Role::Admin => {
            let member = organizations::role(&*app.read()?, organization()?, session.user.id)?;
            match member {
                Some(member) if member.manages() || role == Role::Member => Ok(()),
                _ if role == Role::Admin => Err(err(403, "Admin or owner access required")),
                _ => Err(err(403, "Organization membership required")),
            }
        }
    }
}

const READONLY: &str = "Your role in this project is read-only, so write operations are not permitted. An organization owner or admin can change it in Settings > Team Members.";

/// Adds a change to the agent activity of its organization. Failing to does not undo the change.
pub fn record_agent_write(app: &App, session: &Session, target: &Target, status: u16) {
    let Some(project) = &session.project else {
        return;
    };
    let user = &session.user;
    let recorded = app.db().and_then(|db| {
        db.execute(
            "INSERT INTO agent_write_events(id,organization_id,project_id,user_id,credential_kind,
                credential_ref,method,route,path,status_code,created_at)
             VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            params![
                Uuid::new_v4().to_string(),
                project.org,
                project.id,
                user.id,
                user.kind,
                user.reference,
                target.method,
                target.route,
                target.path,
                status,
                now()
            ],
        )?;
        Ok(())
    });
    if let Err(error) = recorded {
        monitoring::capture_error("failed to record agent write", error.to_string());
    }
}
