//! Who sent a request, and whether it may do what it asks for.

use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, err},
    middleware::endpoint::{Access, Agent, Role, Target},
    models::{credential::Scope, project::Project},
    monitoring,
    repositories::transactional::{
        agent_write_events::{self, NewEvent},
        organizations, personal_access_tokens,
    },
    services::{credentials, project_access, token_usage},
    time::now,
};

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

pub fn identity(app: &App, token: &str) -> Result<Identity> {
    if token.starts_with("twp_") || token.starts_with("tww_") {
        personal(app, token)
    } else {
        signed(app, token)
    }
}

fn personal(app: &App, token: &str) -> Result<Identity> {
    let found = personal_access_tokens::bearer(&*app.read()?, &credentials::hash(token), &now())?;
    let bearer = found.ok_or_else(|| err(401, ""))?;
    token_usage::touch(&bearer.token, bearer.last_used_at.as_deref());
    Ok(Identity {
        id: bearer.user,
        email: bearer.email,
        kind: "pat",
        reference: bearer.token,
        scope: bearer.scope,
    })
}

fn signed(app: &App, token: &str) -> Result<Identity> {
    let claims = credentials::claims(app, token).ok_or_else(|| err(401, ""))?;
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
        let enabled = organizations::agents_may_write(&*app.read()?, project.org)?;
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
        let event = NewEvent {
            organization: project.org,
            project: &project.id,
            user: user.id,
            credential_kind: user.kind,
            credential_ref: &user.reference,
            method: &target.method,
            route: &target.route,
            path: &target.path,
            status,
        };
        agent_write_events::insert(&db, &Uuid::new_v4().to_string(), &event, &now())?;
        Ok(())
    });
    if let Err(error) = recorded {
        monitoring::capture_error("failed to record agent write", error.to_string());
    }
}
