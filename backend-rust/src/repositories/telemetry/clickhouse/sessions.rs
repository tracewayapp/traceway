//! Sessions in ClickHouse.

use chrono::{DateTime, Duration, Utc};

use crate::{
    db::telemetry,
    error::Result,
    repositories::telemetry::sessions::{Ends, NewSession},
    time::stamp,
};

/// The merged rows of the sessions table.
pub const TABLE: &str = "sessions FINAL";
/// The tests of the id and the address of a session for the text each binds.
pub const MATCHES: (&str, &str) = (
    "positionCaseInsensitiveUTF8(toString(id),?)>0",
    "positionCaseInsensitiveUTF8(client_ip,?)>0",
);
/// What the read of a list ends with.
pub const SETTINGS: &str = " SETTINGS join_use_nulls=1";
/// The column that says which row of a session counts, and its placeholder.
pub const VERSION: (&str, &str) = (",version", ",?");

/// The id of a session: there is a column for it.
pub fn session_of(_: &str) -> String {
    "session_id".to_owned()
}

/// ClickHouse keeps both times as DateTime and refuses to compare one with a time it cannot hold.
pub fn held(time: DateTime<Utc>) -> DateTime<Utc> {
    time.clamp(
        DateTime::UNIX_EPOCH,
        DateTime::UNIX_EPOCH + Duration::seconds(u32::MAX.into()),
    )
}

/// What ClickHouse, which has no upsert, already holds for the sessions that arrive without an end.
pub fn recorded_ends(
    db: &telemetry::Connection,
    project: &str,
    sessions: &[NewSession],
) -> Result<Ends> {
    let open: Vec<_> = sessions.iter().filter(|s| s.end.is_none()).collect();
    let starts = || open.iter().map(|session| session.start);
    let (Some(first), Some(last)) = (starts().min(), starts().max()) else {
        return Ok(Ends::new());
    };
    let sql = format!(
        "SELECT toString(id),toUnixTimestamp(started_at),argMax(assumeNotNull(ended_at),version),argMax(duration,version) FROM sessions
         WHERE project_id=? AND started_at BETWEEN ? AND ? AND id IN ({}) AND ended_at IS NOT NULL GROUP BY id,started_at",
        vec!["?"; open.len()].join(",")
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

/// The time of a recording `r`, the last one within a session `o`, and the milliseconds that
/// `Session::settle` arrives at for the session `s` with the recordings `a`.
pub fn length(max: i64, idle: i64, cap: i64) -> (&'static str, String, String) {
    let at = "coalesce(r.ended_at,toDateTime64(r.recorded_at,3))";
    let inside =
        format!("maxIfOrNull({at},{at}<=toDateTime64(o.started_at,3)+INTERVAL {max} MINUTE)");
    let last = format!(
        "greatest(if(assumeNotNull(a.last_activity)>toDateTime64(s.started_at,3)+INTERVAL {max} MINUTE,
         assumeNotNull(coalesce(a.span_activity,toDateTime64(s.started_at,3))),assumeNotNull(a.last_activity)),toDateTime64(s.started_at,3))"
    );
    let length = format!(
        "if(a.last_activity IS NULL,least(intDiv(s.duration,1000000),{cap}),
         least(toInt64(dateDiff('millisecond',toDateTime64(s.started_at,3),if(s.ended_at>{last} AND s.ended_at<{last}+INTERVAL {idle} MINUTE,
         toDateTime64(assumeNotNull(s.ended_at),3),{last}))),{cap}))"
    );
    (at, inside, length)
}
