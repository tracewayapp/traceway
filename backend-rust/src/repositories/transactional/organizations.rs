//! Organizations and who is in them.

use rusqlite::Result;

use crate::Connection;

/// The ids and names of the organizations a user is in, with the user's role.
pub fn roles_of_user(db: &Connection, user: i64) -> Result<Vec<(i64, String, String)>> {
    db.prepare(
        "SELECT o.id,o.name,m.role FROM organizations o
            JOIN organization_users m ON m.organization_id=o.id WHERE m.user_id=? ORDER BY o.id",
    )?
    .query_map([user], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?
    .collect()
}
