//! Organizations and who is in them.

use std::collections::BTreeMap;

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    db::dialect::{EDIT_LOCK, take_turn, time_column},
    models::organization::{Member, Membership, OrgRole, Organization, Person, Reach},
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

pub fn created_at(db: &Connection, id: i64) -> Result<String> {
    db.query_row(
        "SELECT created_at FROM organizations WHERE id=?",
        [id],
        |row| row.get(0),
    )
    .map(display_date)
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
    db.prepare_cached("SELECT agent_write_enabled FROM organizations WHERE id=?")?
        .query_row([id], |row| row.get(0))
}

/// Whether there is no organization and no user.
pub fn is_new_instance(db: &Connection) -> Result<bool> {
    db.query_row(
        "SELECT NOT EXISTS(SELECT 1 FROM organizations) AND NOT EXISTS(SELECT 1 FROM users)",
        [],
        |row| row.get(0),
    )
}

/// Whoever founds the first organization or creates the first account takes turns, until the
/// transaction ends.
pub fn lock_founding(tx: &Connection) -> Result<()> {
    take_turn(tx, "SELECT pg_advisory_xact_lock(824737010)", &[])
}

/// Makes transactions that change something the organization shares take turns: its members, or what
/// has a name no other may have.
pub fn lock(tx: &Connection, id: i64) -> Result<()> {
    let sql = format!("SELECT id FROM organizations WHERE id=?{EDIT_LOCK}");
    tx.query_row(&sql, [id], |_| Ok(())).optional()?;
    Ok(())
}

/// Stores an organization and returns its id.
pub fn insert(db: &Connection, name: &str, timezone: &str, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO organizations(name,timezone,created_at) VALUES (?,?,?) RETURNING id",
        params![name, timezone, time_column(at)],
        |row| row.get(0),
    )
}

pub fn add_owner(db: &Connection, id: i64, user: i64, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO organization_users(user_id,organization_id,role,created_at)
         VALUES (?,?,'owner',?)",
        params![user, id, time_column(at)],
    )?;
    Ok(())
}

/// `role` is the name of one: an instance can be told what a provider's mean.
pub fn add_member(db: &Connection, id: i64, user: i64, role: &str, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO organization_users(user_id,organization_id,role,created_at) VALUES(?,?,?,?)",
        params![user, id, role, time_column(at)],
    )?;
    Ok(())
}

/// Adds somebody who accepted an invitation.
pub fn add_invited(db: &Connection, id: i64, user: i64, role: OrgRole, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO organization_users(organization_id,user_id,role,created_at)
             VALUES(?,?,?,?)",
        params![id, user, role, time_column(at)],
    )?;
    Ok(())
}

/// The organization with a name, else the oldest one.
pub fn named_or_oldest(db: &Connection, name: &str) -> Result<Option<i64>> {
    db.query_row(
        "SELECT id FROM organizations ORDER BY CASE WHEN name=? THEN 0 ELSE 1 END,id LIMIT 1",
        [name],
        |row| row.get(0),
    )
    .optional()
}

/// The name of an organization and the one of a user.
pub fn names(db: &Connection, id: i64, user: i64) -> Result<(String, String)> {
    db.query_row(
        "SELECT o.name,u.name FROM organizations o JOIN users u ON u.id=? WHERE o.id=?",
        [user, id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}

/// The members of an organization and the people who are invited to it.
pub fn places_taken(db: &Connection, id: i64) -> Result<i64> {
    db.query_row(
        "SELECT (SELECT count(*) FROM organization_users WHERE organization_id=?)
            +(SELECT count(*) FROM invitations WHERE organization_id=? AND status='pending')",
        [id, id],
        |row| row.get(0),
    )
}

/// Whether somebody with this address, however it is capitalized, is in an organization.
pub fn has_address(db: &Connection, id: i64, email: &str) -> Result<bool> {
    db.prepare(
        "SELECT 1 FROM organization_users m JOIN users u ON m.user_id=u.id
             WHERE m.organization_id=? AND lower(u.email)=lower(?)",
    )?
    .exists(params![id, email])
}

/// Whether a user is in any organization.
pub fn any_of(db: &Connection, user: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM organization_users WHERE user_id=?")?
        .exists([user])
}

/// The organizations of a user, with what a program signed in for them could do in each.
pub fn reach(db: &Connection, user: i64) -> Result<Vec<Reach>> {
    db.prepare_cached(
        "SELECT o.id,o.name,m.role,o.agent_write_enabled,COUNT(p.id)
                 FROM organization_users m JOIN organizations o ON o.id=m.organization_id
                 LEFT JOIN projects p ON p.organization_id=o.id
                 WHERE m.user_id=? GROUP BY o.id,m.role ORDER BY o.id",
    )?
    .query_map([user], |row| {
        Ok(Reach {
            id: row.get(0)?,
            name: row.get(1)?,
            role: row.get(2)?,
            agent_write_enabled: row.get(3)?,
            project_count: row.get(4)?,
        })
    })?
    .collect()
}

/// The role of a user in an organization, if they are a member.
pub fn role(db: &Connection, organization: i64, user: i64) -> Result<Option<OrgRole>> {
    db.prepare_cached("SELECT role FROM organization_users WHERE organization_id=? AND user_id=?")?
        .query_row([organization, user], |row| row.get(0))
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

/// Gives a user a role in all of their organizations, except in those they own.
pub fn set_role_in_all(db: &Connection, user: i64, role: &str) -> Result<()> {
    db.execute(
        "UPDATE organization_users SET role=? WHERE user_id=? AND role!='owner'",
        params![role, user],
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

/// The timezone of an organization, which old ones may not have.
pub fn timezone(db: &Connection, id: i64) -> Result<Option<String>> {
    db.query_row(
        "SELECT timezone FROM organizations WHERE id=?",
        [id],
        |row| row.get(0),
    )
}

/// The names of the members, by their ids.
pub fn member_names(db: &Connection, organization: i64) -> Result<BTreeMap<i64, String>> {
    db.prepare(
        "SELECT u.id,u.name FROM users u JOIN organization_users m ON m.user_id=u.id
        WHERE m.organization_id=?",
    )?
    .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
    .collect()
}

/// The names and addresses of the members, by their ids.
pub fn people(db: &Connection, organization: i64) -> Result<BTreeMap<i64, Person>> {
    db.prepare(
        "SELECT u.id,u.name,u.email FROM organization_users m JOIN users u ON u.id=m.user_id
        WHERE m.organization_id=?",
    )?
    .query_map([organization], |row| {
        let (name, email) = (row.get(1)?, row.get(2)?);
        Ok((row.get(0)?, Person { name, email }))
    })?
    .collect()
}

pub fn person(db: &Connection, organization: i64, user: i64) -> Result<Option<Person>> {
    db.query_row(
        "SELECT u.email,u.name FROM users u JOIN organization_users m ON m.user_id=u.id
        WHERE m.organization_id=? AND u.id=?",
        [organization, user],
        |row| {
            let (email, name) = (row.get(0)?, row.get(1)?);
            Ok(Person { name, email })
        },
    )
    .optional()
}
