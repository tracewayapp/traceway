//! Sessions, where SQLite and DuckDB agree: both update a row in place.

use chrono::{DateTime, Utc};

use crate::{
    db::telemetry,
    error::Result,
    repositories::telemetry::{
        sessions::{Ends, NewSession},
        store::attributes::text,
    },
};

/// The merged rows of the sessions table.
pub const TABLE: &str = "sessions";
/// The tests of the id and the address of a session for the text each binds.
pub const MATCHES: (&str, &str) = (
    "instr(lower(sessions.id),lower(?))>0",
    "instr(lower(client_ip),lower(?))>0",
);
/// What the read of a list ends with.
pub const SETTINGS: &str = "";
pub const VERSION: (&str, &str) = ("", "");

/// The id of a session: there is an index of the expression.
pub fn session_of(attributes: &str) -> String {
    text(attributes, "session.id")
}

pub fn held(time: DateTime<Utc>) -> DateTime<Utc> {
    time
}

/// The update itself keeps an end.
pub fn recorded_ends(_: &telemetry::Connection, _: &str, _: &[NewSession]) -> Result<Ends> {
    Ok(Ends::new())
}
