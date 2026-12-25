//! Projects and who sees them.

use rusqlite::{OptionalExtension, Result, params};

use crate::Connection;

pub fn framework(db: &Connection, id: &str) -> Result<String> {
    db.query_row("SELECT framework FROM projects WHERE id=?", [id], |row| {
        row.get(0)
    })
}

pub fn name_and_framework(db: &Connection, id: &str) -> Result<(String, String)> {
    db.query_row(
        "SELECT name,framework FROM projects WHERE id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}

/// Whether the project belongs to the organization.
pub fn is_of(db: &Connection, id: &str, organization: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
        .exists(params![id, organization])
}

/// The role of a user in one project, which can differ from the one in its organization.
pub fn role(db: &Connection, id: &str, user: i64) -> Result<Option<String>> {
    db.query_row(
        "SELECT CASE WHEN m.role IN ('owner','admin') THEN m.role
                ELSE COALESCE(r.role,m.role) END
            FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id
            LEFT JOIN project_user_roles r ON r.project_id=p.id AND r.user_id=m.user_id
            WHERE p.id=? AND m.user_id=?",
        params![id, user],
        |row| row.get(0),
    )
    .optional()
}
