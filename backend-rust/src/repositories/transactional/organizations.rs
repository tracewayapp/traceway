//! Organizations and who is in them.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    models::organization::{Member, Membership, OrgRole, Organization},
    time::display_date,
};

pub fn exists(db: &Connection) -> Result<bool> {
    db.prepare_cached("SELECT 1 FROM organizations")?.exists([])
}

pub fn find(db: &Connection, id: i64) -> Result<Option<Organization>> {
    db.query_row(
        "SELECT name,timezone,created_at,agent_write_enabled FROM organizations WHERE id=?",
        [id],
        |row| {
            Ok(Organization {
                id,
                name: row.get(0)?,
                timezone: row.get(1)?,
                created_at: display_date(row.get(2)?),
                agent_write_enabled: row.get(3)?,
            })
        },
    )
    .optional()
}

pub fn set_timezone(db: &Connection, id: i64, timezone: &str) -> Result<()> {
    db.execute(
        "UPDATE organizations SET timezone=? WHERE id=?",
        params![timezone, id],
    )?;
    Ok(())
}

pub fn set_agent_write_enabled(db: &Connection, id: i64, enabled: bool) -> Result<()> {
    db.execute(
        "UPDATE organizations SET agent_write_enabled=? WHERE id=?",
        params![enabled, id],
    )?;
    Ok(())
}

pub fn agents_may_write(db: &Connection, id: i64) -> Result<bool> {
    db.query_row(
        "SELECT agent_write_enabled FROM organizations WHERE id=?",
        [id],
        |row| row.get(0),
    )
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

/// The people of an organization, the first one first.
pub fn members(db: &Connection, organization: i64) -> Result<Vec<Member>> {
    db.prepare_cached(
        "SELECT u.id,u.email,u.name,m.role,m.created_at
                 FROM organization_users m JOIN users u ON m.user_id=u.id
                 WHERE m.organization_id=? ORDER BY m.created_at",
    )?
    .query_map([organization], |row| {
        Ok(Member {
            id: row.get(0)?,
            email: row.get(1)?,
            name: row.get(2)?,
            role: row.get(3)?,
            created_at: display_date(row.get(4)?),
        })
    })?
    .collect()
}

pub fn set_role(db: &Connection, organization: i64, user: i64, role: OrgRole) -> Result<()> {
    db.execute(
        "UPDATE organization_users SET role=? WHERE organization_id=? AND user_id=?",
        params![role, organization, user],
    )?;
    Ok(())
}

/// Takes a user out of an organization, and out of its teams, projects and overrides of schedules.
pub fn remove_member(db: &Connection, organization: i64, user: i64) -> Result<()> {
    db.execute(
        "DELETE FROM organization_users WHERE organization_id=? AND user_id=?",
        [organization, user],
    )?;
    for (table, column, parent) in [
        ("team_members", "team_id", "teams"),
        ("project_user_roles", "project_id", "projects"),
        ("oncall_overrides", "schedule_id", "oncall_schedules"),
    ] {
        db.execute(
            &format!(
                "DELETE FROM {table} WHERE user_id=? AND {column} IN
                    (SELECT id FROM {parent} WHERE organization_id=?)"
            ),
            [user, organization],
        )?;
    }
    Ok(())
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
