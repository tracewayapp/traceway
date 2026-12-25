//! Sign-ins on another device that wait for their user. Only the hash of the device's code is stored.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    models::oauth::{Polled, Waiting},
    time::display_date,
};

pub fn delete_expired(db: &Connection, at: &str) -> Result<()> {
    db.execute("DELETE FROM device_authorizations WHERE expires_at<?", [at])?;
    Ok(())
}

/// A sign-in to store.
pub struct NewDevice<'a> {
    pub hash: &'a str,
    /// What the user types.
    pub user_code: &'a str,
    pub client: &'a str,
    pub expires_at: &'a str,
}

pub fn insert(db: &Connection, new: &NewDevice, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO device_authorizations(device_code_hash,user_code,client_id,expires_at,created_at)
         VALUES(?,?,?,?,?)",
        params![new.hash, new.user_code, new.client, new.expires_at, at],
    )?;
    Ok(())
}

pub fn by_user_code(db: &Connection, user_code: &str) -> Result<Option<Waiting>> {
    db.query_row(
        "SELECT client_id,status,expires_at,created_at
                 FROM device_authorizations WHERE user_code=?",
        [user_code],
        |row| {
            Ok(Waiting {
                client: row.get(0)?,
                status: row.get(1)?,
                expires_at: display_date(row.get(2)?),
                created_at: display_date(row.get(3)?),
            })
        },
    )
    .optional()
}

/// Records a decision. Returns whether the sign-in was still waiting for one.
pub fn decide(db: &Connection, user_code: &str, status: &str, user: Option<i64>) -> Result<bool> {
    let decided = db.execute(
        "UPDATE device_authorizations SET status=?,user_id=? WHERE user_code=? AND status='pending'",
        params![status, user, user_code],
    )?;
    Ok(decided != 0)
}

/// The sign-in of a device, if it has not expired `at` this time.
pub fn by_device_code(db: &Connection, hash: &str, at: &str) -> Result<Option<Polled>> {
    db.query_row(
        "SELECT client_id,status,user_id,last_polled_at,interval_seconds
             FROM device_authorizations WHERE device_code_hash=? AND expires_at>?",
        params![hash, at],
        |row| {
            Ok(Polled {
                client: row.get(0)?,
                status: row.get(1)?,
                user: row.get(2)?,
                last_polled_at: row.get::<_, Option<String>>(3)?.map(display_date),
                interval_seconds: row.get(4)?,
            })
        },
    )
    .optional()
}

/// Records that a device asked, and how many seconds longer it has to wait from now on.
pub fn set_polled(db: &Connection, hash: &str, longer: i64, at: &str) -> Result<()> {
    db.execute(
        "UPDATE device_authorizations
                 SET interval_seconds=interval_seconds+?,last_polled_at=? WHERE device_code_hash=?",
        params![longer, at, hash],
    )?;
    Ok(())
}

/// Returns whether there was one to delete.
pub fn delete(db: &Connection, hash: &str) -> Result<bool> {
    let taken = db.execute(
        "DELETE FROM device_authorizations WHERE device_code_hash=?",
        [hash],
    )?;
    Ok(taken == 1)
}

/// Deletes what expired before a time, and tells how much that was.
pub fn prune(db: &Connection, before: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM device_authorizations WHERE expires_at < ?",
        [before],
    )
}
