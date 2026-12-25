//! Refresh tokens. Those that replaced each other are one family, and only their hashes are stored.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection as Db,
    models::{
        credential::{Connection, Scope},
        oauth::RefreshToken,
    },
    time::display_date,
};

/// The programs `user` is signed in to, once for every token that can be used `at` this time.
pub fn connections(db: &Db, user: i64, at: &str) -> Result<Vec<Connection>> {
    db.prepare_cached(
        "SELECT rt.family_id,rt.client_id,COALESCE(oc.name,''),rt.scope,rt.created_at
             FROM refresh_tokens rt LEFT JOIN oauth_clients oc ON oc.id=rt.client_id
             WHERE rt.user_id=? AND rt.revoked=false AND rt.used=false AND rt.expires_at>?
             ORDER BY rt.created_at DESC",
    )?
    .query_map(params![user, at], |row| {
        Ok(Connection {
            id: row.get(0)?,
            client_id: row.get(1)?,
            client_name: row.get(2)?,
            scope: row.get(3)?,
            last_active_at: display_date(row.get(4)?),
        })
    })?
    .collect()
}

/// A token to store.
pub struct NewRefreshToken<'a> {
    pub hash: &'a str,
    pub family: &'a str,
    pub user: i64,
    pub client: &'a str,
    pub scope: Scope,
    pub expires_at: &'a str,
}

pub fn insert(db: &Db, new: &NewRefreshToken, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO refresh_tokens(token_hash,family_id,user_id,client_id,scope,expires_at,
                created_at)
             VALUES (?,?,?,?,?,?,?)",
        params![
            new.hash,
            new.family,
            new.user,
            new.client,
            new.scope,
            new.expires_at,
            at
        ],
    )?;
    Ok(())
}

pub fn find(db: &Db, hash: &str) -> Result<Option<RefreshToken>> {
    db.query_row(
        "SELECT t.user_id,u.email,t.client_id,t.scope,t.family_id,t.revoked,t.expires_at
             FROM refresh_tokens t JOIN users u ON u.id=t.user_id WHERE t.token_hash=?",
        [hash],
        |row| {
            Ok(RefreshToken {
                user: row.get(0)?,
                email: row.get(1)?,
                client: row.get(2)?,
                scope: row.get(3)?,
                family: row.get(4)?,
                revoked: row.get(5)?,
                expires_at: display_date(row.get(6)?),
            })
        },
    )
    .optional()
}

/// Marks a token as used, which succeeds once even when two instances try.
pub fn use_up(db: &Db, hash: &str, at: &str) -> Result<bool> {
    let changed = db.execute(
        "UPDATE refresh_tokens SET used=true,used_at=?
         WHERE token_hash=? AND used=false AND revoked=false",
        params![at, hash],
    )?;
    Ok(changed > 0)
}

/// When a token that is not revoked was used.
pub fn used_at(db: &Db, hash: &str) -> Result<Option<String>> {
    let used_at: Option<Option<String>> = db
        .query_row(
            "SELECT used_at FROM refresh_tokens WHERE token_hash=? AND revoked=false",
            [hash],
            |row| row.get(0),
        )
        .optional()?;
    Ok(used_at.flatten().map(display_date))
}

pub fn revoke_family(db: &Db, family: &str) -> Result<()> {
    db.execute(
        "UPDATE refresh_tokens SET revoked=true WHERE family_id=?",
        [family],
    )?;
    Ok(())
}

/// Revokes the family that a token is of.
pub fn revoke_family_of(db: &Db, hash: &str) -> Result<()> {
    db.execute(
        "UPDATE refresh_tokens SET revoked=true WHERE family_id IN
            (SELECT family_id FROM refresh_tokens WHERE token_hash=?)",
        [hash],
    )?;
    Ok(())
}

/// Deletes what no longer works, and tells how much that was. A used one is kept for a while, to
/// notice when it is used again.
pub fn prune(db: &Db, at: &str, used_before: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM refresh_tokens
        WHERE revoked=true OR expires_at < ? OR (used=true AND used_at < ?)",
        params![at, used_before],
    )
}
