//! Storing sessions, where SQLite and DuckDB agree: both update a row in place.

use chrono::{DateTime, Utc};

use crate::{
    db::telemetry,
    error::Result,
    repositories::telemetry::sessions::{Ends, NewSession},
};

pub const VERSION: (&str, &str) = ("", "");

pub fn held(time: DateTime<Utc>) -> DateTime<Utc> {
    time
}

/// The update itself keeps an end.
pub fn recorded_ends(_: &telemetry::Connection, _: &str, _: &[NewSession]) -> Result<Ends> {
    Ok(Ends::new())
}
