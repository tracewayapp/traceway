//! Invitations to an organization.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection, Row,
    db::dialect::time_column,
    models::{invitation::Invitation, organization::OrgRole},
    time::display_date,
};

const SELECT: &str = "SELECT i.id,i.organization_id,i.email,i.role,i.invited_by,i.status,
            i.expires_at,i.created_at,u.name,o.name
        FROM invitations i JOIN users u ON u.id=i.invited_by
        JOIN organizations o ON o.id=i.organization_id";

fn read(row: &Row) -> Result<Invitation> {
    Ok(Invitation {
        id: row.get(0)?,
        organization_id: row.get(1)?,
        email: row.get(2)?,
        role: row.get(3)?,
        invited_by: row.get(4)?,
        status: row.get(5)?,
        expires_at: display_date(row.get(6)?),
        created_at: display_date(row.get(7)?),
        inviter_name: row.get(8)?,
        organization_name: row.get(9)?,
    })
}

pub fn pending(db: &Connection, organization: i64) -> Result<Vec<Invitation>> {
    db.prepare(&format!(
        "{} WHERE i.organization_id=? AND i.status='pending' ORDER BY i.created_at DESC",
        SELECT
    ))?
    .query_map([organization], read)?
    .collect()
}

/// The invitations to `email`, however it is capitalized, that can be accepted `at` this time.
pub fn open_for(db: &Connection, email: &str, at: &str) -> Result<Vec<Invitation>> {
    db.prepare(&format!(
        "{} WHERE lower(i.email)=lower(?) AND i.status='pending' AND i.expires_at>?
             ORDER BY i.created_at DESC",
        SELECT
    ))?
    .query_map(params![email, time_column(at)], read)?
    .collect()
}

/// Whether `open_for` has any.
pub fn any_open_for(db: &Connection, email: &str, at: &str) -> Result<bool> {
    db.prepare(
        "SELECT 1 FROM invitations
                 WHERE lower(email)=lower(?) AND status='pending' AND expires_at>?",
    )?
    .exists(params![email, time_column(at)])
}

pub fn by_token(db: &Connection, token: &str) -> Result<Option<Invitation>> {
    db.query_row(&format!("{} WHERE i.token=?", SELECT), [token], read)
        .optional()
}

pub fn find(db: &Connection, id: i64) -> Result<Option<Invitation>> {
    db.query_row(&format!("{} WHERE i.id=?", SELECT), [id], read)
        .optional()
}

/// The organization that an invitation is to.
pub fn organization(db: &Connection, id: i64) -> Result<Option<i64>> {
    db.query_row(
        "SELECT organization_id FROM invitations WHERE id=?",
        [id],
        |row| row.get(0),
    )
    .optional()
}

pub fn is_pending(db: &Connection, organization: i64, email: &str) -> Result<bool> {
    db.prepare(
        "SELECT 1 FROM invitations WHERE organization_id=? AND email=? AND status='pending'",
    )?
    .exists(params![organization, email])
}

/// An invitation to store.
pub struct NewInvitation<'a> {
    pub organization: i64,
    pub email: &'a str,
    pub role: OrgRole,
    pub token: &'a str,
    pub invited_by: i64,
    pub expires_at: &'a str,
}

pub fn insert(db: &Connection, new: &NewInvitation, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO invitations(organization_id,email,role,token,invited_by,status,expires_at,
            created_at)
         VALUES(?,?,?,?,?,'pending',?,?)",
        params![
            new.organization,
            new.email,
            new.role,
            new.token,
            new.invited_by,
            time_column(new.expires_at),
            time_column(at)
        ],
    )?;
    Ok(())
}

/// Returns whether the invitation was still pending.
pub fn accept(db: &Connection, id: i64, at: &str) -> Result<bool> {
    let accepted = db.execute(
        "UPDATE invitations SET status='accepted',accepted_at=? WHERE id=? AND status='pending'",
        params![time_column(at), id],
    )?;
    Ok(accepted == 1)
}

/// Returns whether the invitation was still pending.
pub fn delete_pending(db: &Connection, id: i64) -> Result<bool> {
    let revoked = db.execute(
        "DELETE FROM invitations WHERE id=? AND status='pending'",
        [id],
    )?;
    Ok(revoked != 0)
}
