//! Organizations and who is in them.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    models::organization::{Membership, OrgRole},
};

pub fn exists(db: &Connection) -> Result<bool> {
    db.prepare_cached("SELECT 1 FROM organizations")?.exists([])
}

/// Stores an organization and returns its id.
pub fn insert(db: &Connection, name: &str, timezone: &str, at: &str) -> Result<i64> {
    db.execute(
        "INSERT INTO organizations(name,timezone,created_at) VALUES (?,?,?)",
        params![name, timezone, at],
    )?;
    Ok(db.last_insert_rowid())
}

pub fn add_owner(db: &Connection, id: i64, user: i64, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO organization_users(user_id,organization_id,role,created_at)
         VALUES (?,?,'owner',?)",
        params![user, id, at],
    )?;
    Ok(())
}

/// The role of a user in an organization, if they are a member.
pub fn role(db: &Connection, organization: i64, user: i64) -> Result<Option<OrgRole>> {
    db.query_row(
        "SELECT role FROM organization_users WHERE organization_id=? AND user_id=?",
        [organization, user],
        |row| row.get(0),
    )
    .optional()
}

pub fn has_member(db: &Connection, organization: i64, user: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM organization_users WHERE organization_id=? AND user_id=?")?
        .exists([organization, user])
}

/// The organizations a user is in.
pub fn of_user(db: &Connection, user: i64) -> Result<Vec<Membership>> {
    db.prepare(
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
    .collect()
}

/// The ids and names of the organizations a user is in, with the user's role.
pub fn roles_of_user(db: &Connection, user: i64) -> Result<Vec<(i64, String, String)>> {
    db.prepare(
        "SELECT o.id,o.name,m.role FROM organizations o
            JOIN organization_users m ON m.organization_id=o.id WHERE m.user_id=? ORDER BY o.id",
    )?
    .query_map([user], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?
    .collect()
}
