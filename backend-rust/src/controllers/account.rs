//! What an account sees: its organizations, their projects, and its own preferences.

use std::sync::Arc;

use axum::Router;
use rusqlite::{OptionalExtension, params};
use serde::Serialize;
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    controllers::members::OrgRole,
    error::{Result, err},
    time::display_date,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(crate::controllers::organizations::routes())
        .merge(crate::controllers::preferences::routes())
        .merge(crate::controllers::projects::routes())
        .merge(crate::controllers::slow_endpoints::routes())
}

/// The project of a request, as far as its sender may see it.
#[derive(Clone)]
pub struct Project {
    pub id: String,
    pub org: i64,
    pub readonly: bool,
}

/// The projects a user (the first parameter) sees, with what decides their role in each.
pub const MEMBERSHIP: &str = "FROM projects p
    JOIN organization_users m ON m.organization_id=p.organization_id
    LEFT JOIN project_user_roles r ON r.user_id=m.user_id AND r.project_id=p.id
    WHERE m.user_id=?";

/// A role in one project replaces the role in its organization, except that of its managers.
pub fn effective(role: OrgRole, in_project: Option<OrgRole>) -> OrgRole {
    if role.manages() {
        role
    } else {
        in_project.unwrap_or(role)
    }
}

pub fn access(app: &App, project: Option<&str>, user: i64) -> Result<Project> {
    let id = project
        .and_then(|id| Uuid::parse_str(id).ok())
        .filter(|id| !id.is_nil())
        .ok_or_else(|| err(400, "projectId is required"))?
        .to_string();
    let found = app
        .read()?
        .query_row(
            &format!("SELECT p.organization_id,m.role,r.role {MEMBERSHIP} AND p.id=?"),
            params![user, id],
            |row| {
                Ok((
                    row.get(0)?,
                    effective(row.get(1)?, row.get(2)?) == OrgRole::Readonly,
                ))
            },
        )
        .optional()?;
    let (org, readonly) = found.ok_or_else(|| err(403, "Access denied"))?;
    Ok(Project { id, org, readonly })
}

/// What the dashboard loads when somebody signs in.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Bundle {
    pub token: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub refresh_token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expires_in: Option<i64>,
    user: User,
    /// The project that was created along with the organization.
    #[serde(skip_serializing_if = "Option::is_none")]
    project: Option<crate::controllers::projects::Details>,
    pub projects: Vec<crate::controllers::projects::Details>,
    pub organizations: Vec<Membership>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct User {
    id: i64,
    email: String,
    name: String,
    created_at: String,
}

#[derive(Serialize)]
pub struct Membership {
    id: i64,
    name: String,
    role: OrgRole,
    timezone: String,
}

impl Bundle {
    /// Everything but a token.
    pub fn read(db: &Connection, user: i64, base: &str) -> Result<Self> {
        let account = db
            .query_row(
                "SELECT email,name,created_at FROM users WHERE id=?",
                [user],
                |row| {
                    Ok(User {
                        id: user,
                        email: row.get(0)?,
                        name: row.get(1)?,
                        created_at: display_date(row.get(2)?),
                    })
                },
            )
            .optional()?
            .ok_or_else(|| err(401, ""))?;
        let organizations = db
            .prepare(
                "SELECT o.id,o.name,o.timezone,m.role FROM organizations o
                 JOIN organization_users m ON m.organization_id=o.id WHERE m.user_id=? ORDER BY o.id",
            )?
            .query_map([user], |row| {
                Ok(Membership {
                    id: row.get(0)?,
                    name: row.get(1)?,
                    timezone: row.get(2)?,
                    role: row.get(3)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;
        Ok(Self {
            token: String::new(),
            refresh_token: None,
            expires_in: None,
            user: account,
            project: None,
            projects: crate::controllers::projects::Details::list(db, user, base)?,
            organizations,
        })
    }

    pub fn with_first_project(mut self) -> Self {
        self.project = self.projects.first().cloned();
        self
    }
}
