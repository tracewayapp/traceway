//! Storing what SDKs report about sessions: as OTLP events, or whole in a native report.

use std::{collections::HashMap, net::IpAddr};

use chrono::{DateTime, Duration, Utc};
use serde_json::json;
use uuid::Uuid;

use super::{Attributes, Time, placeholders};
use crate::{
    db::telemetry, error::Result, ingest::exceptions::source::client_resource, time::stamp,
};

pub struct Session {
    pub id: String,
    pub start: Time,
    pub end: Option<Time>,
    /// In nanoseconds.
    pub duration: i64,
    pub attrs: Attributes,
    pub version: String,
    pub server: String,
}

/// The sessions that the log events of one request tell about.
#[derive(Default)]
pub struct Batch(std::collections::BTreeMap<String, Session>);

impl Batch {
    pub fn record(
        &mut self,
        event: &str,
        ts: u64,
        fields: &Attributes,
        res: &Attributes,
        scope: &str,
        scope_version: &str,
    ) {
        if !matches!(
            event,
            "session.start" | "session.end" | "traceway.session.update"
        ) {
            return;
        }
        let Some(id) = [fields, res]
            .into_iter()
            .find_map(|from| from.get("session.id").filter(|id| !id.is_empty()))
            .and_then(|id| Uuid::parse_str(id).ok())
            .filter(|id| !id.is_nil())
            .map(|id| id.to_string())
        else {
            return;
        };
        // Past what the stores can hold, the clock of the device is no use.
        let at = if ts == 0 || ts > u64::from(u32::MAX) * 1_000_000_000 {
            Utc::now()
        } else {
            DateTime::from_timestamp_nanos(ts as i64)
        };
        let start = match started_at(fields, at) {
            Some(start) => start,
            None if event == "session.start" => at,
            None => return,
        };
        let end = if event == "session.end" {
            Some(at)
        } else {
            self.0.get(&id).and_then(|known| known.end)
        };
        let duration = end
            .and_then(|end| (end - start).num_nanoseconds())
            .unwrap_or_default()
            .max(0);
        let session = Session {
            id: id.clone(),
            start,
            end,
            duration,
            attrs: attributes(fields, res, scope, scope_version),
            version: res.get("service.version").cloned().unwrap_or_default(),
            server: res.get("service.name").cloned().unwrap_or_default(),
        };
        self.0.insert(id, session);
    }

    pub fn write(self, db: &telemetry::Connection, project: &str, ip: IpAddr) -> Result<()> {
        let ip = ip.to_string();
        let mut sessions: Vec<_> = self.0.into_values().collect();
        for session in &mut sessions {
            session.attrs.insert("client.ip".into(), ip.clone());
        }
        save(db, project, sessions, &ip)
    }
}

/// The start an event names, in milliseconds or RFC 3339, if it can be that of a session in which
/// something happened `at` this time.
fn started_at(fields: &Attributes, at: Time) -> Option<Time> {
    let named = fields.get("traceway.session.started_at")?;
    let start = match named.parse() {
        Ok(millis) => DateTime::from_timestamp_millis(millis)?,
        Err(_) => named.parse().ok()?,
    };
    (at - Duration::days(1)..=at + Duration::minutes(5))
        .contains(&start)
        .then_some(start)
}

fn attributes(
    fields: &Attributes,
    resource: &Attributes,
    scope: &str,
    scope_version: &str,
) -> Attributes {
    let mut attributes = client_resource(resource);
    attributes.extend(fields.clone());
    attributes.retain(|key, _| {
        !key.starts_with("traceway.session.")
            && !matches!(key.as_str(), "session.id" | "event.name")
    });
    let ours = matches!(
        scope,
        "@tracewayapp/frontend"
            | "@tracewayapp/react-native"
            | "traceway-flutter"
            | "traceway-ios"
            | "traceway-android"
    );
    if ours && !scope_version.is_empty() {
        attributes.insert("traceway.sdk.name".into(), scope.into());
        attributes.insert("traceway.sdk.version".into(), scope_version.into());
    }
    attributes
}

/// How far the version of a row with an end is ahead. ClickHouse keeps the row with the highest
/// version, and an update that missed an end written at the same moment must not survive it.
const END_LEAD: Duration = Duration::days(100 * 365);

/// Stores the sessions. An end that is recorded stays when a later update comes without one.
pub fn save(
    db: &telemetry::Connection,
    project: &str,
    mut sessions: Vec<Session>,
    ip: &str,
) -> Result<()> {
    if cfg!(feature = "pgch") {
        for session in &mut sessions {
            session.start = held_by_clickhouse(session.start);
            session.end = session.end.map(held_by_clickhouse);
        }
    }
    let mut ends = recorded_ends(db, project, &sessions)?;
    let (column, value) = if cfg!(feature = "pgch") {
        (",version", ",?")
    } else {
        ("", "")
    };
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
        if cfg!(feature = "pgch") {
            row.push(&version);
        }
        insert.execute(telemetry::params_from_iter(row))?;
    }
    Ok(())
}

/// ClickHouse keeps both times as DateTime and refuses to compare one with a time it cannot hold.
fn held_by_clickhouse(time: Time) -> Time {
    time.clamp(
        Time::UNIX_EPOCH,
        Time::UNIX_EPOCH + Duration::seconds(u32::MAX.into()),
    )
}

/// The end and duration of a session, by its id and its start in the whole seconds ClickHouse keeps.
type Ends = HashMap<(String, i64), (String, i64)>;

/// What ClickHouse, which has no upsert, already holds for the sessions that arrive without an end.
fn recorded_ends(db: &telemetry::Connection, project: &str, sessions: &[Session]) -> Result<Ends> {
    if !cfg!(feature = "pgch") {
        return Ok(Ends::new());
    }
    let open: Vec<_> = sessions.iter().filter(|s| s.end.is_none()).collect();
    let starts = || open.iter().map(|session| session.start);
    let (Some(first), Some(last)) = (starts().min(), starts().max()) else {
        return Ok(Ends::new());
    };
    let sql = format!(
        "SELECT toString(id),toUnixTimestamp(started_at),argMax(assumeNotNull(ended_at),version),argMax(duration,version) FROM sessions
         WHERE project_id=? AND started_at BETWEEN ? AND ? AND id IN ({}) AND ended_at IS NOT NULL GROUP BY id,started_at",
        placeholders(open.len())
    );
    let window = [
        project.into(),
        stamp(first - Duration::seconds(1)),
        stamp(last),
    ];
    let args = window.into_iter().chain(open.iter().map(|s| s.id.clone()));
    let ends = telemetry::collect(db, &sql, args, |row| {
        Ok(((row.get(0)?, row.get(1)?), (row.get(2)?, row.get(3)?)))
    })?;
    Ok(ends.into_iter().collect())
}
