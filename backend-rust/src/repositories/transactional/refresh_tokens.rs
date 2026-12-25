//! Refresh tokens. Those that replaced each other are one family, and only their hashes are stored.

use rusqlite::{Result, params};

use crate::{Connection as Db, models::credential::Connection, time::display_date};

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
