//! Sessions of browsers and apps.

use std::collections::{BTreeMap, HashMap};

use chrono::{DateTime, Duration, Utc};
use serde_json::json;

use super::store::sessions::{VERSION, held, recorded_ends};
use crate::{db::telemetry, error::Result, time::stamp};

/// A session as an SDK reports it.
pub struct NewSession {
    pub id: String,
    pub start: DateTime<Utc>,
    pub end: Option<DateTime<Utc>>,
    /// In nanoseconds.
    pub duration: i64,
    pub attrs: BTreeMap<String, String>,
    pub version: String,
    pub server: String,
}

/// The end and duration of a session, by its id and its start in the whole seconds ClickHouse keeps.
pub type Ends = HashMap<(String, i64), (String, i64)>;

/// How far the version of a row with an end is ahead. ClickHouse keeps the row with the highest
/// version, and an update that missed an end written at the same moment must not survive it.
const END_LEAD: Duration = Duration::days(100 * 365);

/// Stores the sessions. An end that is recorded stays when a later update comes without one.
pub fn save(
    db: &telemetry::Connection,
    project: &str,
    mut sessions: Vec<NewSession>,
    ip: &str,
) -> Result<()> {
    for session in &mut sessions {
        session.start = held(session.start);
        session.end = session.end.map(held);
    }
    let mut ends = recorded_ends(db, project, &sessions)?;
    let (column, value) = VERSION;
    let mut insert = db.prepare_cached(&format!(
        "INSERT INTO sessions(id,project_id,started_at,ended_at,duration,client_ip,attributes,app_version,server_name,trace_id{column})
        VALUES(?,?,?,?,?,?,?,?,?,?{value}) ON CONFLICT(id) DO UPDATE SET ended_at=coalesce(excluded.ended_at,sessions.ended_at),
        duration=CASE WHEN excluded.duration>0 THEN excluded.duration ELSE sessions.duration END,
        attributes=excluded.attributes,app_version=excluded.app_version,server_name=excluded.server_name,trace_id=''
        WHERE sessions.project_id=excluded.project_id"
    ))?;
    for session in sessions {
        let recorded = match session.end {
            Some(_) => None,
            None => ends.remove(&(session.id.clone(), session.start.timestamp())),
        };
        let (end, duration) = match recorded {
            Some((end, duration)) => (Some(end), duration),
            None => (session.end.map(stamp), session.duration),
        };
        let lead = if end.is_some() {
            END_LEAD
        } else {
            Duration::zero()
        };
        let version = stamp(Utc::now() + lead);
        let start = stamp(session.start);
        let attributes = json!(session.attrs);
        let mut row: Vec<&dyn telemetry::ToSql> = vec![
            &session.id,
            &project,
            &start,
            &end,
            &duration,
            &ip,
            &attributes,
            &session.version,
            &session.server,
            &"",
        ];
        if !column.is_empty() {
            row.push(&version);
        }
        insert.execute(telemetry::params_from_iter(row))?;
    }
    Ok(())
}
