//! Personal access tokens. Only their hashes are stored.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    models::credential::{Bearer, PersonalToken, Scope},
    time::display_date,
};

/// Whose token has this hash, if it is still good `at` this time.
pub fn bearer(db: &Connection, hash: &str, at: &str) -> Result<Option<Bearer>> {
    db.query_row(
        "SELECT p.user_id,u.email,p.id,p.scope,p.last_used_at
             FROM personal_access_tokens p JOIN users u ON u.id=p.user_id
             WHERE p.token_hash=? AND p.revoked=false AND (p.expires_at IS NULL OR p.expires_at>?)",
        params![hash, at],
        |row| {
            Ok(Bearer {
                user: row.get(0)?,
                email: row.get(1)?,
                token: row.get(2)?,
                scope: row.get(3)?,
                last_used_at: row.get(4)?,
            })
        },
    )
    .optional()
}

/// The tokens of a user that are not revoked, the newest first.
pub fn list(db: &Connection, user: i64) -> Result<Vec<PersonalToken>> {
    db.prepare_cached(
        "SELECT id,prefix,name,scope,last_used_at,expires_at,created_at
             FROM personal_access_tokens WHERE user_id=? AND revoked=false
             ORDER BY created_at DESC",
    )?
    .query_map([user], |row| {
        Ok(PersonalToken {
            id: row.get(0)?,
            prefix: row.get(1)?,
            name: row.get(2)?,
            scope: row.get(3)?,
            last_used_at: row.get::<_, Option<String>>(4)?.map(display_date),
            expires_at: row.get::<_, Option<String>>(5)?.map(display_date),
            created_at: display_date(row.get(6)?),
        })
    })?
    .collect()
}

/// A token to store.
pub struct NewToken<'a> {
    pub id: &'a str,
    pub hash: &'a str,
    /// The part of the token that is shown.
    pub prefix: &'a str,
    pub user: i64,
    pub name: &'a str,
    pub scope: Scope,
    pub expires_at: Option<&'a str>,
}

pub fn insert(db: &Connection, new: &NewToken, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO personal_access_tokens
            (id,token_hash,prefix,user_id,name,scope,revoked,expires_at,created_at)
         VALUES(?,?,?,?,?,?,false,?,?)",
        params![
            new.id,
            new.hash,
            new.prefix,
            new.user,
            new.name,
            new.scope,
            new.expires_at,
            at
        ],
    )?;
    Ok(())
}

/// Revokes a token of `user`. Returns whether there was one to revoke.
pub fn revoke(db: &Connection, user: i64, id: &str) -> Result<bool> {
    let revoked = db.execute(
        "UPDATE personal_access_tokens SET revoked=true WHERE user_id=? AND id=? AND revoked=false",
        params![user, id],
    )?;
    Ok(revoked != 0)
}

pub fn set_last_used(db: &Connection, id: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE personal_access_tokens SET last_used_at=? WHERE id=?",
        params![at, id],
    )?;
    Ok(())
}

/// Deletes what no longer works, and tells how much that was.
pub fn prune(db: &Connection, at: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM personal_access_tokens WHERE revoked=true OR expires_at < ?",
        [at],
    )
}
