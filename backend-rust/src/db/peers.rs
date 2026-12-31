//! What other processes on the same PostgreSQL are told, and this one remembers, of changed projects.

use std::{
    sync::Mutex,
    time::{Duration, Instant},
};

use crate::{Connection, error::Result, unwind::Lock};

static LAST_CHANGE: Mutex<Option<Instant>> = Mutex::new(None);

/// Tells the servers that cache projects or rules to drop what they have of one, once the change
/// commits. This server keeps neither for longer than a moment; a Go server next to it does.
#[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
pub fn changed(db: &Connection, channel: &str, project: &str) -> Result<()> {
    *LAST_CHANGE.guard() = Some(Instant::now());
    #[cfg(feature = "pgch")]
    db.query_row(
        "SELECT pg_notify(?,?)",
        rusqlite::params![channel, project],
        |_| Ok(()),
    )?;
    Ok(())
}

/// Whether something was changed in the last `time`, or is about to be: the change may not be
/// committed yet.
pub fn changed_within(time: Duration) -> bool {
    let last = *LAST_CHANGE.guard();
    last.is_some_and(|at| at.elapsed() < time)
}
