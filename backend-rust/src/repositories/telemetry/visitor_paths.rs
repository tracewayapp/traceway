//! The log records that tell which routes sessions moved through.

use chrono::{DateTime, Utc};

use super::attributes::text;
use crate::{
    db::telemetry,
    error::{Error, Result},
    models::{
        session::MAX,
        visitor_path::{EVENT, Record},
    },
    time::stamp,
};

/// Which records to read.
pub struct Scan<'a> {
    pub project: &'a str,
    pub from: DateTime<Utc>,
    pub to: DateTime<Utc>,
    /// Whether to read their attributes, which are empty otherwise.
    pub attributes: bool,
    /// Whether to read the events that say nothing about where a session went.
    pub every_event: bool,
    pub limit: usize,
}

/// Hands each of the records to `each` in the order they happened. `failed` is what a failed read
/// is to the client.
pub fn read(
    db: &telemetry::Connection,
    scan: Scan,
    failed: &dyn Fn(telemetry::Error) -> Error,
    mut each: impl FnMut(Record) -> Result<()>,
) -> Result<()> {
    let sql = format!(
        "SELECT sid,ev,route,timestamp<?1,{attributes} FROM
        (SELECT id,timestamp,{session} AS sid,coalesce({event},'') AS ev,coalesce({route},'') AS route,log_attributes
        FROM log_records WHERE project_id=?2 AND timestamp>=?3 AND timestamp<?4) events
        WHERE sid<>'' AND ((ev='page_view' AND trim(route)<>'') OR ev IN ('session.start','session.end'){all_events})
        ORDER BY timestamp,ev='session.end',id LIMIT {limit}",
        attributes = if scan.attributes { "log_attributes" } else { "'{}'" },
        session = text("log_attributes", "session.id"),
        event = text("log_attributes", EVENT),
        route = text("log_attributes", "http.route"),
        all_events = if scan.every_event {
            " OR timestamp>=?1"
        } else {
            ""
        },
        limit = scan.limit,
    );
    let mut statement = db.prepare(&sql).map_err(failed)?;
    let mut rows = statement
        .query(telemetry::params![
            stamp(scan.from),
            scan.project,
            stamp(scan.from - MAX),
            stamp(scan.to)
        ])
        .map_err(failed)?;
    while let Some(row) = rows.next().map_err(failed)? {
        let record = Record {
            session: row.get(0)?,
            event: row.get(1)?,
            route: row.get(2)?,
            early: row.get(3)?,
            attributes: row.get(4)?,
        };
        each(record)?;
    }
    Ok(())
}
