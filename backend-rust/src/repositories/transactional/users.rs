//! Accounts: their addresses, passwords, and the providers they sign in through.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    db::dialect::{EDIT_LOCK, time_column},
    models::user::{Address, User},
    time::{display_date, restamp},
};

pub fn find(db: &Connection, id: i64) -> Result<Option<User>> {
    db.query_row(
        "SELECT email,name,created_at FROM users WHERE id=?",
        [id],
        |row| {
            Ok(User {
                id,
                email: row.get(0)?,
                name: row.get(1)?,
                created_at: display_date(row.get(2)?),
            })
        },
    )
    .optional()
}

pub fn exists(db: &Connection, email: &str) -> Result<bool> {
    db.prepare_cached("SELECT 1 FROM users WHERE email=?")?
        .exists([email])
}

pub fn email(db: &Connection, id: i64) -> Result<Option<String>> {
    db.query_row("SELECT email FROM users WHERE id=?", [id], |row| row.get(0))
        .optional()
}

/// The name and the email of a user who is known to exist.
pub fn name_and_email(db: &Connection, id: i64) -> Result<(String, String)> {
    db.query_row("SELECT name,email FROM users WHERE id=?", [id], |row| {
        Ok((row.get(0)?, row.get(1)?))
    })
}

/// The email and the name of a user.
pub fn contact(db: &Connection, id: i64) -> Result<Option<(String, String)>> {
    db.query_row("SELECT email,name FROM users WHERE id=?", [id], |row| {
        Ok((row.get(0)?, row.get(1)?))
    })
    .optional()
}

pub fn address(db: &Connection, id: i64) -> Result<Option<Address>> {
    db.query_row(
        "SELECT email,email_verified_at IS NOT NULL FROM users WHERE id=?",
        [id],
        |row| {
            Ok(Address {
                email: row.get(0)?,
                verified: row.get(1)?,
            })
        },
    )
    .optional()
}

/// The id and the hash of the password of the account with an email.
pub fn credentials(db: &Connection, email: &str) -> Result<Option<(i64, String)>> {
    db.query_row(
        "SELECT id,password FROM users WHERE email=?",
        [email],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
    .optional()
}

/// Makes transactions that change something of the user take turns.
pub fn lock(tx: &Connection, id: i64) -> Result<()> {
    let sql = format!("SELECT id FROM users WHERE id=?{EDIT_LOCK}");
    tx.query_row(&sql, [id], |_| Ok(())).optional()?;
    Ok(())
}

/// Stores an account and returns its id, or nothing when the email has one.
pub fn insert(
    db: &Connection,
    email: &str,
    name: &str,
    password_hash: &str,
    at: &str,
) -> Result<Option<i64>> {
    db.query_row(
        "INSERT INTO users(email,name,password,created_at) VALUES (?,?,?,?)
         ON CONFLICT DO NOTHING RETURNING id",
        params![email, name, password_hash, time_column(at)],
        |row| row.get(0),
    )
    .optional()
}

/// `insert` for somebody who proved that the email is theirs.
pub fn insert_verified(
    db: &Connection,
    email: &str,
    name: &str,
    password_hash: &str,
    at: &str,
) -> Result<Option<i64>> {
    db.query_row(
        "INSERT INTO users(name,email,password,created_at,email_verified_at) VALUES(?,?,?,?,?)
         ON CONFLICT DO NOTHING RETURNING id",
        params![name, email, password_hash, time_column(at), time_column(at)],
        |row| row.get(0),
    )
    .optional()
}

/// A link to choose a new password with.
pub struct Reset<'a> {
    pub token: &'a str,
    pub expires_at: &'a str,
    pub requested_at: &'a str,
}

/// Stores a link for the account with an email, if it has none that was requested after `since`.
/// Returns whether it did.
pub fn request_reset(db: &Connection, email: &str, new: &Reset, since: &str) -> Result<bool> {
    let requested = db.execute(
        "UPDATE users SET password_reset_token=?,password_reset_expires_at=?,
            password_reset_requested_at=?
         WHERE email=? AND
            (password_reset_requested_at IS NULL OR password_reset_requested_at<=?)",
        params![
            new.token,
            time_column(new.expires_at),
            time_column(new.requested_at),
            email,
            time_column(since)
        ],
    )?;
    Ok(requested > 0)
}

/// The email of the account that a link is for, if it is still good `at` this time.
pub fn email_by_reset(db: &Connection, token: &str, at: &str) -> Result<Option<String>> {
    db.query_row(
        "SELECT email,password_reset_expires_at FROM users
        WHERE password_reset_token=? AND password_reset_expires_at IS NOT NULL",
        [token],
        |row| Ok((row.get(0)?, restamp(row.get(1)?))),
    )
    .optional()
    // Not compared by the database: Go stores this one in the time zone of its host.
    .map(|found| found.and_then(|(email, expires)| (expires.as_str() > at).then_some(email)))
}

/// Uses up a link. Returns whether it was still good `at` this time.
pub fn reset_password(db: &Connection, token: &str, password_hash: &str, at: &str) -> Result<bool> {
    if email_by_reset(db, token, at)?.is_none() {
        return Ok(false);
    }
    let changed = db.execute(
        "UPDATE users SET password=?,password_reset_token=NULL,password_reset_expires_at=NULL,
            password_reset_requested_at=NULL
         WHERE password_reset_token=?",
        [password_hash, token],
    )?;
    Ok(changed != 0)
}

/// Who somebody is to the provider they sign in through.
pub struct External<'a> {
    pub provider: &'a str,
    pub subject: &'a str,
    pub avatar: &'a str,
}

pub fn by_external(db: &Connection, provider: &str, subject: &str) -> Result<Option<i64>> {
    db.query_row(
        "SELECT id FROM users WHERE oauth_provider=? AND oauth_user_id=?",
        [provider, subject],
        |row| row.get(0),
    )
    .optional()
}

/// The account with an email, however that is capitalized.
pub fn by_address(db: &Connection, email: &str) -> Result<Option<i64>> {
    db.query_row(
        "SELECT id FROM users WHERE lower(email)=lower(?)",
        [email],
        |row| row.get(0),
    )
    .optional()
}

pub fn link(db: &Connection, id: i64, external: &External) -> Result<()> {
    db.execute(
        "UPDATE users SET oauth_provider=?,oauth_user_id=?,avatar_url=? WHERE id=?",
        params![external.provider, external.subject, external.avatar, id],
    )?;
    Ok(())
}

/// Stores an account without a password and returns its id.
pub fn insert_external(
    db: &Connection,
    email: &str,
    name: &str,
    external: &External,
    at: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO users(email,name,password,oauth_provider,oauth_user_id,avatar_url,created_at)
         VALUES(?,?,'',?,?,?,?) RETURNING id",
        params![
            email,
            name,
            external.provider,
            external.subject,
            external.avatar,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

/// Records that a user owns `email`, if that is the address of the account and it has no password.
/// Whoever set one may not be who owns the address.
pub fn verify_address(db: &Connection, id: i64, email: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE users SET email_verified_at=?
             WHERE id=? AND password='' AND lower(email)=lower(?) AND email_verified_at IS NULL",
        params![time_column(at), id, email],
    )?;
    Ok(())
}
