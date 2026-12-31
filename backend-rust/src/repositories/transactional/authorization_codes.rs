//! The codes that clients get tokens for. Only their hashes are stored.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    models::{credential::Scope, oauth::Approved},
    time::display_date,
};

pub fn delete_expired(db: &Connection, at: &str) -> Result<()> {
    db.execute("DELETE FROM authorization_codes WHERE expires_at<?", [at])?;
    Ok(())
}

/// A code to store.
pub struct NewCode<'a> {
    pub hash: &'a str,
    pub client: &'a str,
    pub user: i64,
    pub redirect_uri: &'a str,
    pub challenge: &'a str,
    pub scope: Scope,
    pub expires_at: &'a str,
}

pub fn insert(db: &Connection, new: &NewCode, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO authorization_codes(code_hash,client_id,user_id,redirect_uri,code_challenge,
            scope,expires_at,created_at)
         VALUES(?,?,?,?,?,?,?,?)",
        params![
            new.hash,
            new.client,
            new.user,
            new.redirect_uri,
            new.challenge,
            new.scope,
            new.expires_at,
            at
        ],
    )?;
    Ok(())
}

/// Uses up a code, whether it is still good or not.
pub fn take(db: &Connection, hash: &str) -> Result<Option<Approved>> {
    db.query_row(
        "DELETE FROM authorization_codes WHERE code_hash=?
                 RETURNING user_id,client_id,redirect_uri,code_challenge,scope,expires_at",
        [hash],
        |row| {
            Ok(Approved {
                user: row.get(0)?,
                client: row.get(1)?,
                redirect_uri: row.get(2)?,
                challenge: row.get(3)?,
                scope: row.get(4)?,
                expires_at: display_date(row.get(5)?),
            })
        },
    )
    .optional()
}

/// Deletes what expired before a time, and tells how much that was.
pub fn prune(db: &Connection, before: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM authorization_codes WHERE expires_at < ?",
        [before],
    )
}
