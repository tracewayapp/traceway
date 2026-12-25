//! Who may see and change the dashboards of an organization, and put them on its projects.

use rusqlite::{OptionalExtension, params};
use uuid::Uuid;

use crate::{
    Connection,
    error::{Error, Result, err, validation},
    models::{organization::OrgRole, project::Project},
    repositories::transactional::organizations,
};

pub fn no_dashboard() -> Error {
    err(404, "Dashboard not found")
}

pub fn no_organization() -> Error {
    err(404, "Organization not found")
}

/// Refuses anyone outside the organization, whose dashboards are `missing` to them.
pub fn check_member(
    db: &Connection,
    organization: i64,
    user: i64,
    missing: fn() -> Error,
) -> Result<OrgRole> {
    organizations::role(db, organization, user)?.ok_or_else(missing)
}

/// Refuses, besides, members who may only read.
pub fn check_writer(
    db: &Connection,
    organization: i64,
    user: i64,
    missing: fn() -> Error,
) -> Result<()> {
    if check_member(db, organization, user, missing)? == OrgRole::Readonly {
        return Err(err(403, "You have read-only access to this organization"));
    }
    Ok(())
}

/// Refuses who may not change the project. A member's role can differ there from the one in the
/// organization.
pub fn check_project_writer(db: &Connection, user: i64, project: &str) -> Result<()> {
    let role: Option<String> = db
        .query_row(
            "SELECT CASE WHEN m.role IN ('owner','admin') THEN m.role
                ELSE COALESCE(r.role,m.role) END
            FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id
            LEFT JOIN project_user_roles r ON r.project_id=p.id AND r.user_id=m.user_id
            WHERE p.id=? AND m.user_id=?",
            params![project, user],
            |row| row.get(0),
        )
        .optional()?;
    match role.as_deref() {
        None | Some("readonly") => Err(err(403, "You do not have write access to this project")),
        Some(_) => Ok(()),
    }
}

/// Where a new dashboard goes.
pub struct Destination {
    pub organization: i64,
    /// The projects that show it.
    pub projects: Vec<String>,
}

impl Destination {
    /// What the request names, else the project it came from and its organization.
    pub fn new(
        db: &Connection,
        user: i64,
        organization: Option<i64>,
        projects: Option<Vec<Uuid>>,
        open: Option<Project>,
    ) -> Result<Self> {
        let organization = organization
            .or(open.as_ref().map(|project| project.org))
            .ok_or_else(|| validation("An organization is required."))?;
        check_writer(db, organization, user, no_organization)?;
        let projects = match projects {
            Some(projects) => projects.iter().map(Uuid::to_string).collect(),
            None => open.into_iter().map(|project| project.id).collect(),
        };
        Ok(Self {
            organization,
            projects,
        })
    }
}
