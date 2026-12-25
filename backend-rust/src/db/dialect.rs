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

/// A time of `time::stamp` as the main database keeps it. Go's SQLite driver writes
/// `2006-01-02 15:04:05.9 +0000 UTC`, and SQLite compares times as text, so both servers have to
/// write the same. The tables of credentials and sign-ins hold RFC 3339 in both, without this.
#[cfg(not(feature = "pgch"))]
pub fn time_column(at: &str) -> String {
    let at = at.strip_suffix('Z').unwrap_or(at).replacen('T', " ", 1);
    let shown = if at.contains('.') {
        at.trim_end_matches('0').trim_end_matches('.')
    } else {
        &at
    };
    format!("{shown} +0000 UTC")
}

#[cfg(feature = "pgch")]
pub fn time_column(at: &str) -> String {
    at.to_owned()
}

/// Waits until no other server holds `lock`, a statement of PostgreSQL that takes one until the
/// transaction ends. SQLite has a single writer anyway.
#[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
pub fn take_turn(tx: &Connection, lock: &str, of: &[i64]) -> rusqlite::Result<()> {
    #[cfg(feature = "pgch")]
    tx.query_row(lock, params_from_iter(of), |_| Ok(()))?;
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

#[cfg(all(test, not(feature = "pgch")))]
mod tests {
    use super::time_column;
    use crate::time::display_date;

    #[test]
    fn times_sort_with_those_of_the_go_server() {
        let stored = time_column("2026-12-25T05:47:49.300000000Z");
        assert_eq!(stored, "2026-12-25 05:47:49.3 +0000 UTC");
        assert_eq!(
            time_column("2026-12-25T05:47:50.000000000Z"),
            "2026-12-25 05:47:50 +0000 UTC"
        );
        // Go keeps the reading of its monotonic clock with some.
        let later = "2026-12-25 05:47:49.307554976 +0000 UTC m=+3602.063622361";
        assert!(stored.as_str() < later && *later < *time_column("2026-12-25T05:47:50Z"));
        assert_eq!(display_date(stored), "2026-12-25T05:47:49.3Z");
    }
}
