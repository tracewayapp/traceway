//! What SQLite and PostgreSQL spell differently in the statements of the main database.

use serde_json::Value;

use crate::Connection;

#[cfg(feature = "pgch")]
pub use crate::db::remote::params_from_iter;
#[cfg(not(feature = "pgch"))]
pub use rusqlite::params_from_iter;

/// Whether several servers can share the main database. A SQLite file has one.
pub const SHARED: bool = cfg!(feature = "pgch");

/// Makes a read of a row wait for the transactions that change it. SQLite has a single writer anyway.
pub const EDIT_LOCK: &str = if cfg!(feature = "pgch") {
    " FOR NO KEY UPDATE"
} else {
    ""
};

/// `EDIT_LOCK` for the row of the table `r` alone, in a statement that joins others.
pub const EDIT_LOCK_OF_R: &str = if cfg!(feature = "pgch") {
    " FOR NO KEY UPDATE OF r"
} else {
    ""
};

/// Passes over the rows another worker is busy with.
pub const SKIP_LOCKED: &str = if cfg!(feature = "pgch") {
    " FOR UPDATE SKIP LOCKED"
} else {
    ""
};

/// Waits until no other server holds `lock`, a statement of PostgreSQL that takes one until the
/// transaction ends. SQLite has a single writer anyway.
#[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
pub fn take_turn(tx: &Connection, lock: &str) -> rusqlite::Result<()> {
    #[cfg(feature = "pgch")]
    tx.query_row(lock, [], |_| Ok(()))?;
    Ok(())
}

/// The settings of a channel or a rule for their column. SQLite has always stored them as bytes.
#[cfg(not(feature = "pgch"))]
pub fn config_column(config: &Value) -> Vec<u8> {
    config.to_string().into_bytes()
}

/// They are text here, because `null` bound as JSON would be an SQL one, which the column refuses.
#[cfg(feature = "pgch")]
pub fn config_column(config: &Value) -> String {
    config.to_string()
}
