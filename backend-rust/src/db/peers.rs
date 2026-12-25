//! What other processes on the same PostgreSQL are told.

use crate::{Connection, error::Result};

/// Tells the servers that cache projects or rules to drop what they have of one, once the change
/// commits. This server reads both from the database; a Go server next to it does not.
#[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
pub fn changed(db: &Connection, channel: &str, project: &str) -> Result<()> {
    #[cfg(feature = "pgch")]
    db.query_row(
        "SELECT pg_notify(?,?)",
        rusqlite::params![channel, project],
        |_| Ok(()),
    )?;
    Ok(())
}
