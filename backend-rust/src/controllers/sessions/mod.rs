//! Sessions of browsers and apps: what a user did, the recording of it, and the errors on the way.

mod detail;
mod list;
mod playback;
mod store;
mod timeline;
mod visitor;

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Router,
    routing::{get, post},
};
use chrono::{DateTime, Duration, Utc};
use serde::Serialize;
use serde_json::Value;

use crate::{
    app::App,
    db::telemetry,
    error::{Result, err, invalid},
    middleware::{
        endpoint::{Role::Project, allow},
        extract::Query,
    },
    time::stamp,
};

pub use playback::{Playback, clip};
pub use store::{Batch, Session, save};

type Time = DateTime<Utc>;
type Attributes = BTreeMap<String, String>;

/// The longest a session can last: the SDK's hour and some slack. Older SDKs kept uploading under
/// the id of a session that had ended.
const MAX: Duration = Duration::minutes(65);
/// The SDK ends a session after this long without activity.
const IDLE: Duration = Duration::minutes(15);
const DAY: Duration = Duration::days(1);
/// The merged rows of the sessions table.
const TABLE: &str = if cfg!(feature = "pgch") {
    "sessions FINAL"
} else {
    "sessions"
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/sessions",
            post(allow(Project, list::read).agents_read()),
        )
        .route(
            "/api/sessions/{sessionId}",
            post(allow(Project, detail::read).agents_read()),
        )
        .route(
            "/api/sessions/{sessionId}/recording",
            get(allow(Project, detail::recording)),
        )
        .route(
            "/api/sessions/{sessionId}/timeline",
            get(allow(Project, timeline::read)),
        )
        .route(
            "/api/sessions/recording-reasons",
            get(allow(Project, detail::recording_reasons)),
        )
        .route("/api/visitor-paths", get(allow(Project, visitor::read)))
}

/// A session as the dashboard shows it. Its stored end is only a hint, since a closing tab may not
/// get to report it: `settle` corrects it from what was recorded.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Shown {
    id: String,
    project_id: String,
    started_at: Time,
    #[serde(skip_serializing_if = "Option::is_none")]
    ended_at: Option<Time>,
    duration: i64,
    #[serde(rename = "clientIP")]
    client_ip: String,
    attributes: Value,
    app_version: String,
    server_name: String,
    has_recording: bool,
    #[serde(skip_serializing_if = "String::is_empty")]
    trace_id: String,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    recording_reasons: Vec<Reason>,
}

impl Shown {
    fn read(row: &telemetry::Row) -> Result<Self> {
        let ended_at: Option<String> = row.get("ended_at")?;
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            started_at: telemetry::time(row.get("started_at")?)?,
            ended_at: ended_at.map(telemetry::time).transpose()?,
            duration: row.get("duration")?,
            client_ip: row.get("client_ip")?,
            attributes: row.get("attributes")?,
            app_version: row.get("app_version")?,
            server_name: row.get("server_name")?,
            has_recording: false,
            trace_id: row.get("trace_id")?,
            recording_reasons: Vec::new(),
        })
    }

    /// Ends the session where its recording says it ended, and tells until when what was recorded
    /// belongs to it. `by_duration` in the list computes the same length in SQL.
    fn settle(&mut self, recorded: &[Activity]) -> Time {
        let start = self.started_at;
        let limit = later(start, MAX);
        let reported = self.ended_at;
        let Some(last) = recorded.iter().map(|activity| activity.at).max() else {
            self.ended_at = reported.map(|end| end.min(limit));
            let max = MAX.num_nanoseconds().unwrap_or(i64::MAX);
            self.duration = self.duration.min(max);
            return limit;
        };
        self.has_recording = true;
        let past = last > limit;
        let last = recorded
            .iter()
            .map(|activity| activity.at)
            .filter(|at| *at <= limit)
            .max()
            .unwrap_or(start)
            .max(start);
        let end = reported
            .filter(|end| *end > last && *end < later(last, IDLE))
            .unwrap_or(last)
            .min(limit);
        self.duration = (end - start).num_nanoseconds().unwrap_or_default();
        let quiet_since = Utc::now() - IDLE;
        let over = past
            || reported.is_some_and(|end| end >= last - Duration::seconds(1))
            || recorded.iter().all(|a| a.received <= quiet_since);
        self.ended_at = over.then_some(end);
        if past { end } else { limit }
    }
}

/// A sign of life in a recording: when it happened on the device, and when it arrived.
#[derive(Clone, Copy)]
struct Activity {
    at: Time,
    received: Time,
}

impl Activity {
    /// Reads the columns `recorded_at` and `ended_at`. The older rows only have the first.
    fn read(row: &telemetry::Row) -> Result<Self> {
        let received = telemetry::time(row.get("recorded_at")?)?;
        let ended: Option<String> = row.get("ended_at")?;
        let at = ended.and_then(|ended| telemetry::time(ended).ok());
        Ok(Self {
            at: at.unwrap_or(received),
            received,
        })
    }
}

/// Why a session was recorded: the trigger that fired in it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Reason {
    trigger_id: String,
    name: String,
    sequence: String,
    revision: String,
    fired_at: Option<Time>,
}

impl Reason {
    fn read(row: &telemetry::Row) -> Result<Self> {
        Ok(Self {
            trigger_id: row.get(0)?,
            name: row.get(1)?,
            sequence: row.get(2)?,
            revision: row.get(3)?,
            fired_at: DateTime::from_timestamp_millis(row.get(4)?),
        })
    }
}

/// `by` after `time`, or as late as a time can be: these times come from clients.
fn later(time: Time, by: Duration) -> Time {
    time.checked_add_signed(by).unwrap_or(Time::MAX_UTC)
}

/// `from` to `to` with a day on each side, within which everything of a session is looked up: that
/// keeps the read to a few partitions.
fn days_around(from: Time, to: Time) -> Result<[String; 2]> {
    Ok([
        stamp(from.checked_sub_signed(DAY).ok_or_else(invalid)?),
        stamp(to.checked_add_signed(DAY).ok_or_else(invalid)?),
    ])
}

/// The `from` and `to` of a query string.
fn window(query: &Query) -> Result<(Time, Time)> {
    match (query.text("from").parse(), query.text("to").parse()) {
        (Ok(from), Ok(to)) if from <= to => Ok((from, to)),
        _ => Err(err(
            400,
            "from and to must be RFC 3339 times, from before to",
        )),
    }
}

/// The text a column of attributes holds under `key`.
fn attribute(column: &str, key: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("{column}['{key}']")
    } else if cfg!(feature = "duckdb") {
        format!("json_extract_string({column},'$.\"{key}\"')")
    } else {
        format!("json_extract({column},'$.\"{key}\"')")
    }
}

fn placeholders(count: usize) -> String {
    vec!["?"; count].join(",")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(minutes: i64) -> Time {
        DateTime::UNIX_EPOCH + Duration::minutes(minutes)
    }

    fn session(ended_at: Option<Time>) -> Shown {
        Shown {
            id: String::new(),
            project_id: String::new(),
            started_at: at(0),
            ended_at,
            duration: ended_at.map_or(0, |end| (end - at(0)).num_nanoseconds().unwrap()),
            client_ip: String::new(),
            attributes: Value::Null,
            app_version: String::new(),
            server_name: String::new(),
            has_recording: false,
            trace_id: String::new(),
            recording_reasons: Vec::new(),
        }
    }

    fn settled(ended_at: Option<i64>, recorded: &[i64]) -> (Option<Time>, i64, Time) {
        let recorded = recorded.iter().map(|minute| Activity {
            at: at(*minute),
            received: at(*minute),
        });
        let mut session = session(ended_at.map(at));
        let cutoff = session.settle(&recorded.collect::<Vec<_>>());
        (session.ended_at, session.duration / 60_000_000_000, cutoff)
    }

    #[test]
    fn a_session_ends_where_its_recording_says() {
        assert_eq!(settled(None, &[]), (None, 0, at(65)));
        assert_eq!(settled(Some(90), &[]), (Some(at(65)), 65, at(65)));
        assert_eq!(settled(None, &[3, 9]), (Some(at(9)), 9, at(65)));
        assert_eq!(settled(Some(12), &[9]), (Some(at(12)), 12, at(65)));
        assert_eq!(settled(Some(40), &[9]), (Some(at(9)), 9, at(65)));
        assert_eq!(settled(None, &[9, 600]), (Some(at(9)), 9, at(9)));
    }

    #[test]
    fn a_session_whose_recording_goes_on_has_no_end() {
        let mut session = session(None);
        session.started_at = Utc::now() - Duration::minutes(20);
        let at = Utc::now() - Duration::minutes(1);
        session.settle(&[Activity { at, received: at }]);
        assert!(session.has_recording && session.ended_at.is_none());
    }
}
