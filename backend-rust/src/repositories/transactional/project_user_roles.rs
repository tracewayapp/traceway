//! What members may do in single projects, where that is not what they may do in the organization.

use rusqlite::{Result, params};

use crate::{
    Connection,
    db::dialect::time_column,
    models::organization::{OrgRole, ProjectRole},
};

/// The projects of an organization with the role of `user` in each.
pub fn list(db: &Connection, organization: i64, user: i64) -> Result<Vec<ProjectRole>> {
    db.prepare_cached(
        "SELECT p.id,p.name,p.framework,r.role FROM projects p
             LEFT JOIN project_user_roles r ON p.id=r.project_id AND r.user_id=?
             WHERE p.organization_id=? ORDER BY p.created_at",
    )?
    .query_map([user, organization], |row| {
        Ok(ProjectRole {
            project_id: row.get(0)?,
            name: row.get(1)?,
            framework: row.get(2)?,
            role: row.get(3)?,
        })
    })?
    .collect()
}

pub fn set(db: &Connection, project: &str, user: i64, role: OrgRole, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO project_user_roles(project_id,user_id,role,created_at) VALUES(?,?,?,?)
                 ON CONFLICT(project_id,user_id) DO UPDATE SET role=excluded.role",
        params![project, user, role, time_column(at)],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, project: &str, user: i64) -> Result<()> {
    db.execute(
        "DELETE FROM project_user_roles WHERE project_id=? AND user_id=?",
        params![project, user],
    )?;
    Ok(())
}
