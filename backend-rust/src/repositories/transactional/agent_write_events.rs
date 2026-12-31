//! What agents changed in an organization, or tried to.

use rusqlite::{Result, params};

use crate::{Connection, models::agent_write::AgentWrite, time::display_date};

pub fn count(db: &Connection, organization: i64) -> Result<usize> {
    db.query_row(
        "SELECT COUNT(*) FROM agent_write_events WHERE organization_id=?",
        [organization],
        |row| row.get(0),
    )
}

/// The changes in an organization, the last one first.
pub fn list(
    db: &Connection,
    organization: i64,
    size: usize,
    offset: usize,
) -> Result<Vec<AgentWrite>> {
    db.prepare_cached(
        "SELECT e.*,coalesce(p.name,'') AS project_name,coalesce(u.email,'') AS user_email,
                coalesce(t.name,c.name,'') AS credential_name
             FROM agent_write_events e
             LEFT JOIN projects p ON CAST(p.id AS TEXT)=e.project_id
             LEFT JOIN users u ON u.id=e.user_id
             LEFT JOIN personal_access_tokens t
                ON t.id=e.credential_ref AND e.credential_kind='pat'
             LEFT JOIN oauth_clients c ON c.id=e.credential_ref AND e.credential_kind='oauth'
             WHERE e.organization_id=? ORDER BY e.created_at DESC LIMIT ? OFFSET ?",
    )?
    .query_map(params![organization, size, offset], |row| {
        Ok(AgentWrite {
            id: row.get("id")?,
            organization_id: organization,
            project_id: row.get("project_id")?,
            project_name: row.get("project_name")?,
            user_id: row.get("user_id")?,
            user_email: row.get("user_email")?,
            credential_kind: row.get("credential_kind")?,
            credential_ref: row.get("credential_ref")?,
            credential_name: row.get("credential_name")?,
            method: row.get("method")?,
            route: row.get("route")?,
            path: row.get("path")?,
            status_code: row.get("status_code")?,
            created_at: display_date(row.get("created_at")?),
        })
    })?
    .collect()
}

/// A change to store.
pub struct NewEvent<'a> {
    pub organization: i64,
    pub project: &'a str,
    pub user: i64,
    pub credential_kind: &'a str,
    pub credential_ref: &'a str,
    pub method: &'a str,
    pub route: &'a str,
    pub path: &'a str,
    pub status: u16,
}

pub fn insert(db: &Connection, id: &str, new: &NewEvent, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO agent_write_events(id,organization_id,project_id,user_id,credential_kind,
                credential_ref,method,route,path,status_code,created_at)
             VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        params![
            id,
            new.organization,
            new.project,
            new.user,
            new.credential_kind,
            new.credential_ref,
            new.method,
            new.route,
            new.path,
            new.status,
            at
        ],
    )?;
    Ok(())
}

/// Deletes what was written before a time, and tells how much that was.
pub fn prune(db: &Connection, before: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM agent_write_events WHERE created_at < ?",
        [before],
    )
}
