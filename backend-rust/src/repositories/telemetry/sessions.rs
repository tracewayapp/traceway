//! Sessions: what the SDKs reported about them, and the lists and pages the dashboard shows.

use std::collections::{BTreeMap, HashMap};

use chrono::{DateTime, Duration, Utc};
use serde_json::json;

use super::{
    attributes, session_recordings,
    store::sessions::{MATCHES, SETTINGS, TABLE, VERSION, held, length, recorded_ends},
    suggestions::Source,
};
use crate::{
    db::telemetry,
    error::{Result, invalid},
    models::session::{Exception, IDLE, MAX, Session, SessionFilter},
    time::stamp,
};

type Time = DateTime<Utc>;

const DAY: Duration = Duration::days(1);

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

/// `from` to `to` with a day on each side, within which everything of a session is looked up: that
/// keeps the read to a few partitions.
pub fn days_around(from: Time, to: Time) -> Result<[String; 2]> {
    Ok([
        stamp(from.checked_sub_signed(DAY).ok_or_else(invalid)?),
        stamp(to.checked_add_signed(DAY).ok_or_else(invalid)?),
    ])
}

pub fn placeholders(count: usize) -> String {
    vec!["?"; count].join(",")
}

fn read(row: &telemetry::Row) -> Result<Session> {
    let ended_at: Option<String> = row.get("ended_at")?;
    Ok(Session {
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

/// The sessions a list is about, as the part of a statement from its `FROM` on.
pub struct Sessions {
    sql: String,
    args: Vec<String>,
}

impl Sessions {
    /// Those that match `filter` and that one trigger of each of `triggers` recorded.
    pub fn new(project: &str, filter: &SessionFilter, triggers: &[Vec<String>]) -> Self {
        let mut sql = format!("FROM {TABLE} WHERE project_id=? AND started_at BETWEEN ? AND ?");
        let mut args = vec![
            project.into(),
            stamp(filter.from_date),
            stamp(filter.to_date),
        ];
        let search = filter.search.trim();
        if !search.is_empty() {
            let (id, ip) = MATCHES;
            let attributes = attributes::any_value("sessions.attributes");
            sql += &format!(" AND ({id} OR {ip} OR {attributes})");
            args.extend(std::iter::repeat_n(search.to_owned(), 3));
        }
        for filter in filter
            .attribute_filters
            .iter()
            .filter(|f| !f.key.is_empty())
        {
            let (test, values) = attributes::test(filter, "sessions.attributes");
            sql += &format!(" AND {test}");
            args.extend(values);
        }
        for any_of in triggers {
            sql += &format!(
                " AND id IN (SELECT session_id FROM session_recording_reasons
                WHERE project_id=? AND trigger_id IN ({}))",
                placeholders(any_of.len())
            );
            args.push(project.into());
            args.extend_from_slice(any_of);
        }
        Self { sql, args }
    }

    /// `self` in the order of the length `Session::settle` arrives at.
    fn by_duration(mut self, filter: &SessionFilter, project: &str) -> Result<Self> {
        let (recorded, length) = settled_length();
        self.sql = format!(
            "SELECT s.* FROM (SELECT * {}) AS s {recorded} ORDER BY {length}",
            self.sql
        );
        self.args.extend([
            project.into(),
            stamp(filter.from_date),
            stamp(filter.to_date),
            project.into(),
        ]);
        self.args
            .extend(days_around(filter.from_date, filter.to_date)?);
        Ok(self)
    }
}

/// What the sessions have to filter by.
pub fn source(sessions: Sessions) -> Source<'static> {
    Source {
        from: sessions.sql,
        args: sessions.args,
        fields: &[],
        attributes: &[("sessions.attributes", "")],
    }
}

pub fn count(db: &telemetry::Connection, sessions: &Sessions) -> Result<usize> {
    let count = db
        .prepare_cached(&format!("SELECT count(*) {}", sessions.sql))?
        .query_row(telemetry::params_from_iter(&sessions.args), |row| {
            row.get(0)
        })?;
    Ok(count)
}

/// The page of the sessions that `filter` asks for.
pub fn list(
    db: &telemetry::Connection,
    project: &str,
    filter: &SessionFilter,
    mut sessions: Sessions,
) -> Result<Vec<Session>> {
    let tie = if filter.order_by == "duration" {
        sessions = sessions.by_duration(filter, project)?;
        "s.id"
    } else {
        sessions.sql = format!("SELECT * {} ORDER BY started_at", sessions.sql);
        "id"
    };
    let dir = if filter.sort_direction == "asc" {
        "ASC"
    } else {
        "DESC"
    };
    let sql = format!(
        "{} {dir}, {tie} {dir} LIMIT {} OFFSET {}{}",
        sessions.sql,
        filter.pagination.size(),
        filter.pagination.offset(),
        SETTINGS,
    );
    let mut sessions = telemetry::collect(db, &sql, &sessions.args, read)?;
    let range = (filter.from_date, filter.to_date);
    session_recordings::settle(db, project, range, &mut sessions)?;
    Ok(sessions)
}

/// What to join the sessions `s` with, and the milliseconds `Session::settle` arrives at for each.
fn settled_length() -> (String, String) {
    let (max, idle) = (MAX.num_minutes(), IDLE.num_minutes());
    let cap = MAX.num_milliseconds();
    let (at, inside, length) = length(max, idle, cap);
    let recorded = format!(
        "LEFT JOIN (SELECT r.session_id AS sid,max({at}) AS last_activity,{inside} AS span_activity FROM session_recordings r
         JOIN (SELECT id,started_at FROM {TABLE} WHERE project_id=? AND started_at BETWEEN ? AND ?) AS o ON o.id=r.session_id
         WHERE r.project_id=? AND r.recorded_at BETWEEN ? AND ? GROUP BY r.session_id) AS a ON a.sid=s.id"
    );
    (recorded, length)
}

/// The last session under `id`, or the last that started within a day of `around`.
pub fn newest(
    db: &telemetry::Connection,
    project: &str,
    id: &str,
    around: Option<Time>,
) -> Result<Option<Session>> {
    let mut args = vec![project.to_owned(), id.to_owned()];
    let mut bounds = "";
    if let Some(at) = around {
        args.extend(days_around(at, at)?);
        bounds = "AND started_at BETWEEN ? AND ?";
    }
    let sql = format!(
        "SELECT * FROM {TABLE} WHERE project_id=? AND id=? {bounds} ORDER BY started_at DESC LIMIT 1"
    );
    Ok(telemetry::collect(db, &sql, args, read)?.pop())
}

/// The errors of a session that `started` then, up to `cutoff`.
pub fn exceptions(
    db: &telemetry::Connection,
    project: &str,
    id: &str,
    started: Time,
    cutoff: Time,
) -> Result<Vec<Exception>> {
    let [from, to] = days_around(started, started)?;
    telemetry::collect(
        db,
        "SELECT id,exception_hash,stack_trace,recorded_at,is_message FROM exceptions_v2
        WHERE project_id=? AND session_id=? AND recorded_at BETWEEN ? AND ? AND recorded_at<=?
        ORDER BY recorded_at",
        [project, id, &from, &to, &stamp(cutoff)],
        |row| {
            Ok(Exception {
                id: row.get(0)?,
                exception_hash: row.get(1)?,
                stack_trace: row.get(2)?,
                recorded_at: telemetry::time(row.get(3)?)?,
                is_message: row.get(4)?,
            })
        },
    )
}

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
