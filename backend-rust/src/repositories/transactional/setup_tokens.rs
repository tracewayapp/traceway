//! The tokens setup programs work with. Only their hashes are stored.

use rusqlite::{OptionalExtension, Result, params};

use crate::{Connection, models::setup::Session};

/// Who holds the token with a hash, if it is still good `at` this time and they may still add
/// projects.
pub fn session(db: &Connection, hash: &str, at: &str) -> Result<Option<Session>> {
    db.query_row(
        "SELECT s.user_id,s.organization_id,o.name,u.email FROM setup_tokens s
             JOIN users u ON u.id=s.user_id
             JOIN organizations o ON o.id=s.organization_id
             JOIN organization_users m
                ON m.user_id=s.user_id AND m.organization_id=s.organization_id
             WHERE m.role<>'readonly' AND s.token_hash=? AND s.expires_at>?",
        params![hash, at],
        |row| {
            Ok(Session {
                user: row.get(0)?,
                organization: row.get(1)?,
                organization_name: row.get(2)?,
                email: row.get(3)?,
            })
        },
    )
    .optional()
}

/// A token to store.
pub struct NewSetupToken<'a> {
    pub id: &'a str,
    pub hash: &'a str,
    /// The part of the token that is shown.
    pub prefix: &'a str,
    pub user: i64,
    pub organization: i64,
    pub expires_at: &'a str,
}

/// Stores a token in place of the one its user had for the organization.
pub fn replace(db: &Connection, new: &NewSetupToken, at: &str) -> Result<()> {
    db.execute(
        "DELETE FROM setup_tokens WHERE user_id=? AND organization_id=?",
        [new.user, new.organization],
    )?;
    db.execute(
        "INSERT INTO setup_tokens(id,token_hash,prefix,user_id,organization_id,created_at,
            expires_at)
         VALUES(?,?,?,?,?,?,?)",
        params![
            new.id,
            new.hash,
            new.prefix,
            new.user,
            new.organization,
            at,
            new.expires_at
        ],
    )?;
    Ok(())
}

/// Deletes what expired before a time, and tells how much that was.
pub fn prune(db: &Connection, before: &str) -> Result<usize> {
    db.execute("DELETE FROM setup_tokens WHERE expires_at < ?", [before])
}
