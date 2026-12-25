//! Programs that registered themselves to sign users in.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::{Value, json};

use crate::{Connection, models::oauth::Client};

pub fn insert(
    db: &Connection,
    id: &str,
    name: &str,
    redirect_uris: &[String],
    at: &str,
) -> Result<()> {
    db.execute(
        "INSERT INTO oauth_clients(id,name,redirect_uris,created_at) VALUES(?,?,?,?)",
        params![id, name, json!(redirect_uris), at],
    )?;
    Ok(())
}

pub fn find(db: &Connection, id: &str) -> Result<Option<Client>> {
    let found: Option<(String, Value)> = db
        .query_row(
            "SELECT name,redirect_uris FROM oauth_clients WHERE id=?",
            [id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?;
    Ok(found.map(|(name, uris)| Client {
        name,
        redirect_uris: serde_json::from_value(uris).unwrap_or_default(),
    }))
}

/// Deletes the clients nobody signed in with, and tells how many those were.
pub fn prune(db: &Connection, created_before: &str) -> Result<usize> {
    db.execute(
        "DELETE FROM oauth_clients WHERE created_at < ?
            AND NOT EXISTS (SELECT 1 FROM refresh_tokens
                WHERE refresh_tokens.client_id=oauth_clients.id)
            AND NOT EXISTS (SELECT 1 FROM authorization_codes
                WHERE authorization_codes.client_id=oauth_clients.id)",
        [created_before],
    )
}
